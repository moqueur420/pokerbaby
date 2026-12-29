package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.ModelOutput;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.SeatChips;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.pokerbaby.simulation.Fixtures.*;
import static io.pokerbaby.simulation.TestModel.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
class BatchFailureTest {
    @TempDir Path temp;

    @ParameterizedTest
    @ValueSource(strings = {"duplicate", "foreign", "missing", "extra", "wrongInput", "version", "index",
            "policy", "logProb", "value", "exception", "null"})
    void sim13RejectsWholeGroupBeforeApplyingAnyActionOrSampling(String fault) throws IOException {
        var config = config(fixture("config/pairs.json"));
        var first = new Pb1(42, 17, -29).streams();
        var last = new Pb1(42, 123, 456).streams();
        try (var a = hand(0, first); var b = hand(1, last); var foreign = hand(9, new Pb1(1, 2, 3).streams())) {
            var pending = (HandStepper.Evaluation) a.current();
            var other = (HandStepper.Evaluation) b.current();
            var extra = (HandStepper.Evaluation) foreign.current();
            var model = new TestModel(rows -> {
                var out = new ArrayList<>(reverse(rows));
                var key = other.requestId();
                var input = other.input();
                var empty = OptionalDouble.empty();
                switch (fault) {
                    case "duplicate" -> out.set(0, out.getLast());
                    case "foreign" -> out.set(0, uniform(extra));
                    case "missing" -> out.removeFirst();
                    case "extra" -> out.add(uniform(extra));
                    case "wrongInput" -> out.set(0, new BatchEvaluator.Reply(key, uniform(pending).output()));
                    case "version" -> out.set(0, new BatchEvaluator.Reply(key,
                            new ModelOutput.Selected(input, SECOND, 0, empty, empty)));
                    case "index" -> out.set(0, new BatchEvaluator.Reply(key, selected(input, 1)));
                    case "policy" -> out.set(0, new BatchEvaluator.Reply(key,
                            new ModelOutput.Policy(input, MODEL, List.of(1d, 1d, 0d, 0d, 0d), empty)));
                    case "logProb" -> out.set(0, new BatchEvaluator.Reply(key,
                            new ModelOutput.Selected(input, MODEL, 0, OptionalDouble.of(1), empty)));
                    case "value" -> out.set(0, new BatchEvaluator.Reply(key,
                            new ModelOutput.Selected(input, MODEL, 0, empty, OptionalDouble.of(Double.NaN))));
                    case "exception" -> throw new IOException("private cards");
                    case "null" -> { return null; }
                    default -> throw new AssertionError(fault);
                }
                return out;
            });
            try (var service = new BatchService(model.options(8), config)) {
                var error = assertThrows(SimulationException.class, () -> service.advance(List.of(b, a)));
                assertEquals(3, error.code());
                assertFalse(error.description().contains("private cards"));
                boolean specific = List.of("wrongInput", "version", "index", "policy", "logProb", "value")
                        .contains(fault);
                assertEquals(specific ? 1L : 0L, error.diagnostic("test").get("unit"));
                assertSame(pending, a.current());
                assertSame(other, b.current());
                assertEquals(new Random(17).nextLong(), first.a().nextLong());
                assertEquals(new Random(123).nextLong(), last.a().nextLong());
            }
        }
    }

    private static HandStepper hand(int unit, Pb1.Streams streams) {
        return hand(unit, streams, FACTORY);
    }

    private static HandStepper hand(int unit, Pb1.Streams streams, AgentFactory.Model factory) {
        var state = HandEngine.start(GameConfig.DEFAULT, new HandMeta("test", List.of("A", "B")),
                SeatChips.of(10000, 10000), 0, Deck.shuffled(unit));
        return new HandStepper(unit, 0, 0, state, HandPlayers.create(factory, factory, unit, 0), streams);
    }

    @ParameterizedTest
    @ValueSource(strings = {"foreign", "duplicate", "timeout", "version"})
    void ppoRejectsBadGroupBeforeEitherDrawOrBlockCommit(String fault) throws IOException {
        var current = new AgentDescriptor("G0", ModelAdapter.HU_FEATURES_VERSION, ModelAdapter.POT_GRID_VERSION,
                Optional.of("G0"), Optional.of("a".repeat(64)), Optional.empty());
        var old = new AgentDescriptor("G1", ModelAdapter.HU_FEATURES_VERSION, ModelAdapter.POT_GRID_VERSION,
                Optional.of("G1"), Optional.of("b".repeat(64)), Optional.empty());
        var model = factory(current);
        var registry = AgentRegistry.standard();
        registry.register(model);
        var config = settings("pairs", Map.of("agentA", "G0", "agentB", "G0", "units", 2, "blockSize", 2));
        var first = new Pb1(42, 17, -29).streams();
        var second = new Pb1(42, 123, 456).streams();
        try (var a = hand(0, first, model); var b = hand(1, second, model);
             var other = hand(9, new Pb1(42, 3, 4).streams(), model)) {
            var one = a.current();
            var two = b.current();
            var foreign = (HandStepper.Evaluation) other.current();
            var evaluator = new BatchEvaluator() {
                @Override public boolean supports(AgentDescriptor id) { return current.equals(id); }

                @Override public List<Reply> evaluate(List<HandStepper.Evaluation> requests) throws Exception {
                    if (fault.equals("timeout")) new CountDownLatch(1).await();
                    var replies = new ArrayList<Reply>();
                    for (var request : requests) {
                        boolean last = request == requests.getLast();
                        var key = request.requestId();
                        if (last && fault.equals("duplicate")) key = requests.getFirst().requestId();
                        if (last && fault.equals("foreign")) key = foreign.requestId();
                        var weights = request.input().mask().stream().map(flag -> flag ? 1d : 0d).toList();
                        var id = last && fault.equals("version") ? old : current;
                        replies.add(new Reply(key, new ModelOutput.Policy(request.input(), id, weights, OptionalDouble.of(0))));
                    }
                    return replies;
                }
            };
            var options = new BatchOptions(evaluator, 16, 2, 1000, fault.equals("timeout") ? 100 : 5000);
            try (var service = new BatchService(options, config(config))) {
                assertThrows(SimulationException.class, () -> service.advance(List.of(a, b)));
                assertSame(one, a.current());
                assertSame(two, b.current());
                assertEquals(new Random(17).nextLong(), first.a().nextLong());
                assertEquals(new Random(-29).nextLong(), first.b().nextLong());
                assertEquals(new Random(123).nextLong(), second.a().nextLong());
                assertEquals(new Random(456).nextLong(), second.b().nextLong());
            }
            var output = temp.resolve("rejected");
            var source = Files.writeString(temp.resolve("config.json"), config);
            var failure = assertThrows(SimulationException.class, () ->
                    SimulationRunner.run(source, output, registry, options, ExperienceSink.ppo()));
            String reason = switch (fault) {
                case "foreign" -> "unknown requestId";
                case "duplicate" -> "duplicate requestId";
                case "timeout" -> "timed out";
                default -> "Incompatible model descriptor";
            };
            for (String part : List.of(reason, "unit=", "leg=0", "handIndex=0", "decisionIndex=0", "agentId=G0")) {
                assertTrue(failure.description().contains(part), failure.description());
            }
            assertNoPublication(output, 3);
        }
    }

    private Path input() throws IOException {
        return Files.writeString(temp.resolve("in.json"), settings("pairs", Map.of(
                "agentA", MODEL.agentId(), "agentB", MODEL.agentId(), "units", 1)));
    }

    @Test
    void staleReplyOnSecondLegCannotPublishTheFirstLeg() throws IOException {
        var input = input();
        var first = new AtomicReference<BatchEvaluator.Reply>();
        var evaluator = new TestModel(rows -> {
            var request = rows.getFirst();
            first.compareAndSet(null, new BatchEvaluator.Reply(request.requestId(), selected(request.input(), 0)));
            return List.of(first.get());
        });
        var out = temp.resolve("rejected");
        var error = assertThrows(SimulationException.class, () ->
                SimulationRunner.run(input, out, registry(), evaluator.options(8)));
        assertEquals(3, error.code());
        assertEquals(1, error.diagnostic("test").get("leg"));
        assertTrue(error.description().contains("stale"));
        assertNoPublication(out, 3);
    }

    @Test
    void hungEvaluatorCannotKeepTheRunnerAliveOrApplyLateAnswers() throws Exception {
        var input = input();
        var release = new CountDownLatch(1);
        var returned = new CountDownLatch(1);
        var model = new TestModel(rows -> {
            // Both the timed-out future and the closing executor can interrupt us.
            // Simulate an uncooperative external service that still returns a late reply.
            while (release.getCount() != 0) {
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    // Deliberately ignore cancellation only in this test double.
                }
            }
            returned.countDown();
            return reverse(rows);
        });
        var out = temp.resolve("timeout");
        try {
            var error = assertThrows(SimulationException.class, () -> SimulationRunner.run(input, out, registry(),
                    new BatchOptions(model, 1, 1024, Long.MAX_VALUE, 200)));
            assertEquals(3, error.code());
            assertTrue(error.description().contains("timed out"));
            assertNoPublication(out, 3);
        } finally {
            release.countDown();
        }
        assertTrue(returned.await(5, TimeUnit.SECONDS));
        assertNoPublication(out, 3);
    }

    @Test
    void cancellationInterruptsOutstandingEvaluationAndClosesAllTables() throws Exception {
        var input = input();
        var entered = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var model = new TestModel(rows -> {
            entered.countDown();
            try {
                new CountDownLatch(1).await();
                throw new AssertionError();
            } finally {
                stopped.countDown();
            }
        });
        var failure = new AtomicReference<SimulationException>();
        var out = temp.resolve("stop");
        Thread runner = Thread.ofPlatform().start(() -> {
            try {
                SimulationRunner.run(input, out, registry(), model.options(8));
            } catch (SimulationException error) {
                failure.set(error);
            }
        });
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
        } finally {
            runner.interrupt();
            assertTrue(runner.join(Duration.ofSeconds(5)));
        }
        assertTrue(stopped.await(5, TimeUnit.SECONDS));
        assertEquals(130, failure.get().code());
        assertNoPublication(out, 130);
    }

    private static void assertNoPublication(Path out, int code) throws IOException {
        assertFalse(Files.exists(out.resolve("hands.ndjson")));
        assertFalse(Files.exists(out.resolve("blocks/0")));
        assertEquals(0, Json.number(Json.parse(Files.readAllBytes(out.resolve("checkpoint.json"))), "nextBlock"));
        assertEquals("FAILED", Json.parse(Files.readAllBytes(out.resolve("manifest.json"))).get("status"));
        assertEquals(code, Json.number(Json.parse(Files.readAllBytes(out.resolve("failure.json"))), "code"));
    }
}
