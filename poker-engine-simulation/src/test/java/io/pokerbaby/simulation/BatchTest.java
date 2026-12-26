package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.ModelInput;
import io.pokerbaby.agents.SinglePositionEvaluator;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandEvent;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.HandState;
import io.pokerbaby.engine.SeatChips;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static io.pokerbaby.simulation.Fixtures.*;
import static io.pokerbaby.simulation.TestModel.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
class BatchTest {
    @TempDir Path temp;

    @ParameterizedTest
    @ValueSource(strings = {"independent", "paired", "match"})
    void sim12ArbitraryOrderingSameFilesAndReplayForEveryBatchSize(String mode) throws IOException {
        var base = mode.equals("match") ? "match" : "pairs";
        var config = temp.resolve("config.json");
        var reference = temp.resolve("reference");
        String source = settings(base, Map.of("mode", mode, "units", 17, "agentA", MODEL.agentId(),
                "agentB", mode.equals("independent") ? SECOND.agentId() : MODEL.agentId(), "blockSize", 5));
        Files.writeString(config, source);
        var expected = SimulationRunner.run(config, reference, registry(), null, ExperienceSink.ndjson());
        String records = ExperienceTest.confirmed(reference);
        assertEquals(expected.decisions() + expected.hands(), records.lines().count());
        var replay = new ByteArrayOutputStream();
        SimulationRunner.reproduce(reference, 3, replay, registry());
        for (int threads : List.of(1, 4)) {
            var fields = Json.parse(source.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            fields.put("threads", threads);
            Files.writeString(config, Json.encode(fields));
            for (int size : List.of(1, 8, 1024)) {
                var out = temp.resolve("t" + threads + "-" + size);
                var model = new TestModel();
                var options = model.options(size);
                assertEquals(expected, SimulationRunner.run(config, out, registry(), options, ExperienceSink.ndjson()));
                assertEquals(records, ExperienceTest.confirmed(out));
                assertTrue(model.largest.get() <= Math.min(size, options.maxTables()));
                assertTrue(model.largest.get() >= (size == 1 ? 1 : 2));
                for (String file : List.of("hands.ndjson", "summary.json", "results.sha256")) {
                    assertEquals(-1L, Files.mismatch(reference.resolve(file), out.resolve(file)), file);
                }
                var manifest = Json.parse(Files.readAllBytes(out.resolve("manifest.json")));
                assertEquals(size, Json.number(Json.fields(manifest.get("batch"), "batch"), "batchSize"));
                var actual = new ByteArrayOutputStream();
                SimulationRunner.reproduce(out, 3, actual, registry(), options);
                assertArrayEquals(replay.toByteArray(), actual.toByteArray());
            }
        }
    }

    @Test
    void oneTableNeverWaitsForAnotherAndDoesNotConstructLocalEvaluators() throws IOException {
        var input = Files.writeString(temp.resolve("one.json"), settings("pairs", Map.of(
                "units", 1, "mode", "independent", "agentA", MODEL.agentId(), "agentB", MODEL.agentId())));
        var model = new TestModel();
        var registry = new AgentRegistry();
        registry.register(new AgentFactory.Model(MODEL, () -> fail("No local model in this run")));
        var batch = new BatchOptions(model, 1, 1024, Long.MAX_VALUE, 5000);
        assertEquals(1, SimulationRunner.run(input, temp.resolve("one"), registry, batch).hands());
        assertEquals(1, model.largest.get());
    }

    @Test
    void mixedModelAndLocalAgentsUseSeparateBoundedTables() throws IOException {
        var input = Files.writeString(temp.resolve("mixed.json"), settings("pairs",
                Map.of("agentB", MODEL.agentId(), "threads", 4, "units", 20)));
        var model = new TestModel();
        var result = SimulationRunner.run(input, temp.resolve("mixed"), registry(),
                new BatchOptions(model, 1, 1024, 1000, 10000));
        assertEquals(SimulationRunner.run(input, temp.resolve("single"), registry()), result);
        assertEquals(1, model.largest.get());
    }

    @Test
    void limitsAndVersionSupportAreCheckedBeforeAnyOutputOrPlayerCreation() throws IOException {
        var model = new TestModel();
        assertEquals(2, assertThrows(SimulationException.class, () -> new BatchOptions(null, 1, 1, 1, 1)).code());
        assertThrows(SimulationException.class, () -> new BatchOptions(model, 0, 1, 1, 1));
        assertThrows(SimulationException.class, () -> new BatchOptions(model, 1, -1, 1, 1));
        assertThrows(SimulationException.class, () -> new BatchOptions(model, 1, 1, 0, 1));
        assertThrows(SimulationException.class, () -> new BatchOptions(model, 1, 1, 1, -1));
        var input = Files.writeString(temp.resolve("in.json"), settings("pairs",
                Map.of("agentA", "probe", "agentB", MODEL.agentId())));
        var registry = new AgentRegistry();
        var calls = new AtomicInteger();
        registry.register(new AgentFactory.Direct(AgentDescriptor.standard("probe"), () -> {
            calls.incrementAndGet();
            return (v, r) -> Action.fold();
        }));
        registry.register(factory(descriptor(MODEL.agentId(), "c")));
        var out = temp.resolve("missing");
        var error = assertThrows(SimulationException.class, () ->
                SimulationRunner.run(input, out, registry, model.options(8)));
        assertEquals(2, error.code());
        assertTrue(error.getMessage().contains(MODEL.agentId()));
        assertFalse(Files.exists(out));
        assertEquals(0, calls.get());
    }

    @Test
    void sim17WebAdapterAndBatchedServiceUseSameInputActionAndNextRandom() throws IOException {
        var pre = start(10000);
        var flop = HandEngine.apply(HandEngine.apply(pre, 0, Action.call()), 1, Action.check());
        var shortRaise = start(150);
        var states = List.of(pre, flop, shortRaise);
        var tables = new ArrayList<HandStepper>();
        var randoms = new ArrayList<Pb1.Streams>();
        var config = config(fixture("config/pairs.json"));
        try (var service = new BatchService(new TestModel().options(8), config)) {
            for (int i = 0; i < states.size(); i++) {
                var streams = new Pb1(42, 37, 17).streams();
                randoms.add(streams);
                tables.add(new HandStepper(i, 0, 0, states.get(i),
                        HandPlayers.create(FACTORY, FACTORY, i, 0), streams));
            }
            var expected = new ArrayList<Action>();
            var next = new ArrayList<Long>();
            for (int i = 0; i < states.size(); i++) {
                var state = states.get(i);
                int seat = state.actingSeat().orElseThrow();
                var random = new Random(seat == 0 ? 37 : 17);
                ModelInput pending = ((HandStepper.Evaluation) tables.get(i).current()).input();
                var agent = new ModelAdapter(MODEL).asAgent(input -> {
                    assertEquals(input.features(), pending.features());
                    assertEquals(input.actions(), pending.actions());
                    assertEquals(input.mask(), pending.mask());
                    if (state == shortRaise) {
                        assertEquals(Action.raiseTo(150), pending.action(3));
                        assertFalse(pending.mask().get(4));
                    }
                    return SinglePositionEvaluator.uniform(MODEL).evaluate(input);
                });
                expected.add(agent.decide(state.viewFor(seat), random));
                next.add(random.nextLong());
            }
            service.advance(tables);
            for (int i = 0; i < tables.size(); i++) {
                var step = tables.get(i).current();
                var history = step instanceof HandStepper.Finished end ? end.history().events()
                        : ((HandStepper.Evaluation) step).input().features().history();
                var applied = history.stream().filter(HandEvent.ActionTaken.class::isInstance)
                        .map(HandEvent.ActionTaken.class::cast).toList().getLast();
                assertEquals(expected.get(i), applied.action());
                var streams = randoms.get(i);
                assertEquals(next.get(i), (applied.seat() == 0 ? streams.a() : streams.b()).nextLong());
            }
        } finally {
            tables.forEach(HandStepper::close);
        }
    }

    private static HandState start(long stack) {
        return HandEngine.start(GameConfig.DEFAULT, new HandMeta("test", List.of("A", "B")),
                SeatChips.of(stack, 10000), 0, Deck.shuffled(42));
    }
}
