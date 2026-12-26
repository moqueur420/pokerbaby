package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.PokerAgent;
import io.pokerbaby.agents.SinglePositionEvaluator;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.json.HandHistoryJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static io.pokerbaby.simulation.Fixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class RunnerFailureTest {
    @TempDir Path temp;

    @Test
    void failureCoordinatesAreRepeatableAndDoNotDiscloseTheExceptionMessage() throws IOException {
        var config = Files.writeString(temp.resolve("config.json"), settings("pairs", Map.of("agentB", "broken")));
        var dir = temp.resolve("failed");
        var registry = AgentRegistry.standard();
        registry.register(new AgentFactory.Direct(AgentDescriptor.standard("broken"), () -> (view, random) -> {
            if (view.meta().handId().equals("paired-0-1-0")) throw new IllegalStateException("private data");
            return view.legalActions().canCheck() ? Action.check() : Action.call();
        }));
        var error = assertThrows(SimulationException.class, () -> SimulationRunner.run(config, dir, registry));
        assertEquals(3, error.code());
        assertEquals("FAILED", Json.parse(Files.readAllBytes(dir.resolve("manifest.json"))).get("status"));
        for (String file : new String[]{"summary.json", "results.sha256", "hands.ndjson", "blocks/0", "blocks/.work-0", ".hands.tmp"}) {
            assertFalse(Files.exists(dir.resolve(file)), file);
        }
        byte[] diagnostic = Files.readAllBytes(dir.resolve("failure.json"));
        var fields = Json.parse(diagnostic);
        assertEquals(3, Json.number(fields, "code"));
        assertEquals(0, Json.number(fields, "unit"));
        assertEquals(1, Json.number(fields, "leg"));
        assertEquals(0, Json.number(fields, "handIndex"));
        assertEquals(0, Json.number(fields, "decisionIndex"));
        assertEquals("B", fields.get("actor"));
        assertEquals("broken", fields.get("agentId"));
        assertNull(fields.get("eventNumber"));
        assertFalse(Json.string(fields, "message").contains("private data"));
        var output = new ByteArrayOutputStream();
        var replay = assertThrows(SimulationException.class, () ->
                SimulationRunner.reproduce(dir, 0, output, registry));
        assertEquals(0, output.size());
        assertTrue(replay.description().contains("unit=0 leg=1 handIndex=0 decisionIndex=0 actor=B agentId=broken"));
        assertEquals(error.diagnostic("revision"), replay.diagnostic("revision"));
        assertArrayEquals(diagnostic, Files.readAllBytes(dir.resolve("failure.json")));
    }

    @Test
    void reproduceChecksAllAgentVersionsBeforePlaying() throws IOException {
        Path config = Files.writeString(temp.resolve("config.json"),
                settings("pairs", Map.of("agentA", "test-model", "units", 1)));
        Path dir = temp.resolve("model");
        var creations = new AtomicInteger();
        var registry = model("a", creations);
        SimulationRunner.run(config, dir, registry);
        assertEquals(2, creations.get());
        assertThrows(IllegalStateException.class, () -> registry.register(
                new AgentFactory.Direct(AgentDescriptor.standard("late"), () -> fail())));
        var replay = new ByteArrayOutputStream();
        SimulationRunner.reproduce(dir, 0, replay, model("a", creations));
        assertArrayEquals(Files.readAllBytes(dir.resolve("hands.ndjson")), replay.toByteArray());
        var changed = assertThrows(SimulationException.class, () ->
                SimulationRunner.reproduce(dir, 0, replay, model("b", creations)));
        assertEquals(5, changed.code());
        assertTrue(changed.getMessage().contains("agentA.modelSha256"));
        assertEquals(4, creations.get());
        var missing = assertThrows(SimulationException.class, () -> SimulationRunner.reproduce(dir, 0, replay));
        assertTrue(missing.getMessage().contains("agentA"));
        assertEquals(5, missing.code());
    }

    private static AgentRegistry model(String weight, AtomicInteger creations) {
        var registry = AgentRegistry.standard();
        var version = new AgentDescriptor("test-model", ModelAdapter.OBSERVATION_VERSION, ModelAdapter.ACTION_VERSION,
                Optional.of("v1"), Optional.of(weight.repeat(64)), Optional.of("c".repeat(64)));
        registry.register(new AgentFactory.Model(version, () -> {
            creations.incrementAndGet();
            return SinglePositionEvaluator.uniform(version);
        }));
        return registry;
    }

    @Test
    void writingAHistoricalHandPreservesTheCoordinatesOfTheFailure() throws IOException {
        var match = config(settings("match", Map.of("agentA", "calling-v1", "agentB", "calling-v1")));
        var player = new UnitPlayer(match, AgentRegistry.standard());
        var disk = assertThrows(SimulationException.class, () -> player.play(1, new Summary(), (unit, history) -> {
            if (history.header().meta().handId().endsWith("-h2")) throw new IOException("out of space");
        }));
        assertEquals(5, disk.code());
        assertEquals(1L, disk.diagnostic("test").get("unit"));
        assertEquals(1L, disk.diagnostic("test").get("handIndex"));

        var invalid = resource("invalid/payout.json");
        var history = assertThrows(SimulationException.class, () -> player.play(0, new Summary(), (unit, hand) ->
                HandHistoryJson.readCompleted(invalid)));
        assertEquals(4, history.code());
        assertEquals(7, history.diagnostic("test").get("eventNumber"));
        assertEquals(0L, history.diagnostic("test").get("handIndex"));
    }

    @Test
    void factoriesCannotFailSilentlyOrShareBothPlayers() throws IOException {
        var config = config(settings("pairs", Map.of("agentA", "own", "agentB", "own")));
        for (boolean broken : new boolean[]{true, false}) {
            var registry = new AgentRegistry();
            PokerAgent singleton = (v, r) -> fail("No actions");
            registry.register(new AgentFactory.Direct(AgentDescriptor.standard("own"), () -> {
                if (broken) throw new IllegalStateException("private data");
                return singleton;
            }));
            var player = new UnitPlayer(config, registry);
            var failure = assertThrows(SimulationException.class, () -> player.firstHand(0));
            assertEquals(3, failure.code());
            assertEquals(broken ? "A" : "B", failure.diagnostic("test").get("actor"));
            assertFalse(failure.description().contains("private data"));
        }
    }

    @Test
    void diskFailureDuringBlockFinalizationCannotPublishSuccess() throws IOException {
        var config = Files.writeString(temp.resolve("input.json"),
                settings("pairs", Map.of("agentA", "obstacle", "units", 1)));
        var dir = temp.resolve("blocked");
        var registry = AgentRegistry.standard();
        registry.register(new AgentFactory.Direct(AgentDescriptor.standard("obstacle"), () -> (view, rng) -> {
            try {
                Files.createDirectories(dir.resolve("blocks/0/obstacle"));
            } catch (IOException ex) {
                fail(ex);
            }
            return view.legalActions().canCheck() ? Action.check() : Action.call();
        }));
        var error = assertThrows(SimulationException.class, () -> SimulationRunner.run(config, dir, registry));
        assertEquals(5, error.code());
        assertTrue(Files.isDirectory(dir.resolve("blocks/0/obstacle")));
        assertEquals("FAILED", Json.parse(Files.readAllBytes(dir.resolve("manifest.json"))).get("status"));
        assertEquals(5, Json.number(Json.parse(Files.readAllBytes(dir.resolve("failure.json"))), "code"));
        assertFalse(Files.exists(dir.resolve("results.sha256")));
    }
}
