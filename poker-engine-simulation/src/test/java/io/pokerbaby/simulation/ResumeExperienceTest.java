package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.HandEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static io.pokerbaby.simulation.ExperienceTest.confirmed;
import static io.pokerbaby.simulation.Fixtures.settings;
import static io.pokerbaby.simulation.RecoveryTest.*;
import static io.pokerbaby.simulation.TestModel.*;
import static org.junit.jupiter.api.Assertions.*;

class ResumeExperienceTest {
    @TempDir Path temp;

    @Test
    void sim09FirstFailureAndAllPreviousActionsCanBeReproducedWithoutPublishingAnything() throws IOException {
        var trace = new ArrayList<List<HandEvent>>();
        var registry = AgentRegistry.standard();
        registry.register(new AgentFactory.Direct(AgentDescriptor.standard("probe"), () -> (view, random) -> {
            String id = view.meta().handId();
            if (id.startsWith("paired-6-")) {
                trace.add(view.history().events());
                if (id.startsWith("paired-6-1") && view.history().events().stream()
                        .filter(HandEvent.ActionTaken.class::isInstance).count() >= 3) {
                    throw new IllegalStateException("private");
                }
            }
            return view.legalActions().canCheck() ? Action.check() : Action.call();
        }));
        var source = Files.writeString(temp.resolve("in.json"), settings("pairs",
                Map.of("agentA", "probe", "agentB", "calling-v1", "blockSize", 1)));
        var dir = temp.resolve("failure");
        var error = assertThrows(SimulationException.class, () -> SimulationRunner.run(source, dir, registry));
        var diagnostic = read(dir, "failure.json");
        assertEquals(3, Json.number(diagnostic, "code"));
        assertEquals(6, Json.number(diagnostic, "unit"));
        assertEquals(1, Json.number(diagnostic, "leg"));
        assertTrue(Json.number(diagnostic, "decisionIndex") >= 3);
        assertEquals("FAILED", read(dir, "manifest.json").get("status"));
        var before = contents(dir);
        var original = List.copyOf(trace);
        assertTrue(original.size() >= 5);
        trace.clear();
        var out = new ByteArrayOutputStream();
        var again = assertThrows(SimulationException.class, () -> SimulationRunner.reproduce(dir, 6, out, registry));
        assertEquals(error.description(), again.description());
        assertEquals(original, trace);
        assertEquals(0, out.size());
        assertEquals(before, contents(dir));
    }

    private static ExperienceSink.Factory collector(boolean fail, Set<Long> opened) {
        return new ExperienceSink.Factory("experience-v1", Map.of(), block -> {
            assertTrue(opened.add(block));
            var encoder = new NdjsonExperience();
            return new ExperienceSink() {
                @Override public String decision(DecisionSample sample) throws IOException {
                    if (fail && sample.unit() == 6 && sample.leg() == 1) throw new IOException("private cards");
                    return encoder.decision(sample);
                }

                @Override public String handEnd(HandEnd end) {
                    return encoder.handEnd(end);
                }
            };
        });
    }

    @Test
    void sim16ResumeWithNewWorkersAndBatchSizePublishesEveryRecordExactlyOnce() throws IOException {
        var file = Files.writeString(temp.resolve("input.json"), settings("pairs", Map.of(
                "agentA", MODEL.agentId(), "agentB", MODEL.agentId(), "blockSize", 1, "units", 13)));
        var dir = temp.resolve("attempt");
        var service = new TestModel();
        var registry = registry();
        var error = assertThrows(SimulationException.class, () -> SimulationRunner.run(file, dir, registry,
                service.options(1), collector(true, new HashSet<>())));
        assertEquals(5, error.code());
        assertEquals(6L, error.diagnostic("test").get("unit"));
        assertEquals(1, error.diagnostic("test").get("leg"));
        var old = read(dir, "checkpoint.json");
        long next = Json.number(old, "nextBlock");
        assertTrue(next >= 5 && next <= 6);
        String prior = confirmed(dir);
        assertFalse(prior.contains("\"unit\":6,"));
        var saved = contents(dir);
        assertFalse(Files.exists(dir.resolve("blocks/6")));
        var trace = new ByteArrayOutputStream();
        SimulationRunner.reproduce(dir, 0, trace, registry, service.options(8));
        assertTrue(trace.size() > 0);
        assertEquals(saved, contents(dir));

        var creations = new AtomicInteger();
        for (String field : List.of("modelSha256", "observationVersion", "actionVersion", "agentA")) {
            var other = AgentRegistry.standard();
            if (!field.equals("agentA")) {
                var different = new AgentDescriptor(MODEL.agentId(),
                        field.equals("observationVersion") ? "new-features" : MODEL.observationVersion(),
                        field.equals("actionVersion") ? "new-actions" : MODEL.actionVersion(),
                        MODEL.modelVersion(), field.equals("modelSha256") ? SECOND.modelSha256() : MODEL.modelSha256(),
                        MODEL.parametersSha256());
                other.register(new AgentFactory.Direct(different, () -> {
                    creations.incrementAndGet();
                    return (view, random) -> Action.fold();
                }));
            }
            var mismatch = assertThrows(SimulationException.class, () ->
                    SimulationRunner.resume(dir, 4, other, service.options(8), ExperienceSink.ndjson()));
            assertEquals(5, mismatch.code());
            assertTrue(mismatch.description().contains(field), mismatch::description);
            assertEquals(saved, contents(dir));
        }
        assertEquals(0, creations.get());
        for (var sink : new ExperienceSink.Factory[]{null,
                new ExperienceSink.Factory("other", Map.of(), k -> fail()),
                new ExperienceSink.Factory("experience-v1", Map.of("mode", "other"), k -> fail())}) {
            var mismatch = assertThrows(SimulationException.class, () ->
                    SimulationRunner.resume(dir, 4, registry, service.options(8), sink));
            assertEquals(5, mismatch.code());
            assertTrue(mismatch.description().contains("experience"));
            assertEquals(saved, contents(dir));
        }

        // A ready but unconfirmed directory must not be visible and will be recalculated.
        Path tail = Files.createDirectory(dir.resolve("blocks/" + next));
        Files.writeString(tail.resolve(ExperienceFile.NAME), "bogus");
        assertEquals(prior, confirmed(dir));
        Set<Long> opened = ConcurrentHashMap.newKeySet();
        var actual = SimulationRunner.resume(dir, 4, registry, service.options(1024), collector(false, opened));
        assertEquals(13 - next, opened.size());
        assertTrue(opened.stream().allMatch(block -> block >= next && block < 13));
        var reference = temp.resolve("reference");
        var expected = SimulationRunner.run(file, reference, registry, null, ExperienceSink.ndjson());
        assertEquals(expected, actual);
        assertFiles(reference, dir);
        String records = confirmed(dir);
        assertTrue(records.startsWith(prior));
        assertEquals(confirmed(reference), records);
        assertEquals(expected.hands() + expected.decisions(), records.lines().count());
        for (long block = 0; block < next; block++) {
            contents(dir.resolve("blocks/" + block)).forEach((path, value) -> assertEquals(saved.get(path), value));
        }
        assertFalse(Files.exists(dir.resolve("failure.json")));
        var manifest = read(dir, "manifest.json");
        assertEquals(old.get("runId"), manifest.get("runId"));
        var attempts = (List<?>) manifest.get("attempts");
        assertEquals(2, attempts.size());
        var first = Json.fields(attempts.getFirst(), "attempt");
        assertEquals("FAILED", first.get("status"));
        assertEquals(1, Json.number(Json.fields(first.get("batch"), "batch"), "batchSize"));
        var second = Json.fields(attempts.getLast(), "attempt");
        assertEquals(next, Json.number(second, "fromBlock"));
        assertEquals(4, Json.number(second, "threads"));
        assertEquals(1024, Json.number(Json.fields(second.get("batch"), "batch"), "batchSize"));
    }
}
