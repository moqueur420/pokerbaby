package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.engine.Action;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.pokerbaby.simulation.Fixtures.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(90)
class ParallelRunTest {
    @TempDir Path temp;

    @Test
    void moreWorkersThanPairsAndACheckpointChainCoverExactlyThreeBlocks() throws IOException {
        var file = configFile("pairs", Map.of("units", 3, "threads", 8, "blockSize", 1));
        var target = temp.resolve("pairs");
        var result = SimulationRunner.run(file, target);
        assertEquals(6, result.hands());
        assertEquals(3, result.units());
        assertEquals(fixture("expected/hands.ndjson").lines().limit(6).toList(),
                Files.readAllLines(target.resolve("hands.ndjson")));
        var checkpoint = verifyCheckpoint(target, 3);
        assertEquals(Json.parse(Files.readAllBytes(target.resolve("summary.json"))), checkpoint.get("summary"));
        var fields = config(Files.readString(file)).fields();
        fields.remove("threads");
        assertEquals(Block.hex(Pb1.sha256().digest(Json.encode(fields).getBytes(UTF_8))), checkpoint.get("configSha256"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"paired", "independent", "match"})
    void stableAcrossFiveThreadCountsAndDifferentBlockSizes(String mode) throws IOException {
        var base = temp.resolve("t1");
        int[] sizes = {9, 6, 4, 3, 2};
        SimulationRunner.Result reference = null;
        for (int i = 0; i < sizes.length; i++) {
            int threads = 1 << i;
            var options = Map.of("mode", mode, "units", 33, "threads", threads, "blockSize", sizes[i]);
            var config = configFile(mode.equals("match") ? "match" : "pairs", options);
            Path out = temp.resolve("t" + threads);
            var result = SimulationRunner.run(config, out);
            if (threads == 1) reference = result;
            assertEquals(reference, result);
            for (String file : List.of("summary.json", "results.sha256", "hands.ndjson")) {
                assertEquals(-1L, Files.mismatch(base.resolve(file), out.resolve(file)), file + " threads=" + threads);
            }
            assertEquals(result.hands(), Files.readAllLines(out.resolve("hands.ndjson")).size());
            verifyCheckpoint(out, Math.ceilDiv(33, sizes[i]));
        }
    }

    @Test
    void errorInSecondLegOfPairSixLeavesOnlyTheConfirmedPrefix() throws IOException {
        var registry = AgentRegistry.standard();
        registry.register(new AgentFactory.Direct(AgentDescriptor.standard("failure-v1"), () -> (view, rng) -> {
            if (view.meta().handId().equals("paired-6-1-0")) throw new IllegalStateException("test failure");
            return view.legalActions().canCheck() ? Action.check() : Action.call();
        }));
        var file = configFile("pairs", Map.of("agentB", "failure-v1", "threads", 2, "blockSize", 1));
        var out = temp.resolve("failed");
        var error = assertThrows(SimulationException.class, () -> SimulationRunner.run(file, out, registry));
        assertEquals(3, error.code());
        assertEquals("FAILED", Json.parse(Files.readAllBytes(out.resolve("manifest.json"))).get("status"));
        var failure = Json.parse(Files.readAllBytes(out.resolve("failure.json")));
        assertEquals(6, Json.number(failure, "unit"));
        assertEquals(1, Json.number(failure, "leg"));
        assertEquals("B", failure.get("actor"));
        var checkpoint = Json.parse(Files.readAllBytes(out.resolve("checkpoint.json")));
        long confirmed = Json.number(checkpoint, "nextBlock");
        // Block 6 cannot start until at least 3 predecessors have been committed (window = 4).
        assertTrue(confirmed >= 3 && confirmed <= 6);
        verifyCheckpoint(out, confirmed);
        assertEquals(2 * confirmed, Json.number(Json.fields(checkpoint.get("summary"), "summary"), "hands"));
        var lines = fixture("expected/hands.ndjson").lines().toList();
        for (int b = 0; b < confirmed; b++) {
            assertEquals(lines.subList(2 * b, 2 * b + 2), Files.readAllLines(out.resolve("blocks/" + b + "/hands.ndjson")));
        }
        assertFalse(Files.exists(out.resolve("hands.ndjson")));
        assertFalse(Files.exists(out.resolve("results.sha256")));
        var replay = new ByteArrayOutputStream();
        var again = assertThrows(SimulationException.class, () -> SimulationRunner.reproduce(out, 6, replay, registry));
        assertEquals(error.diagnostic("test"), again.diagnostic("test"));
        assertEquals(0, replay.size());
    }

    @Test
    void interruptJoinsWorkersAndLeavesNoPendingBlocks() throws Exception {
        var registry = AgentRegistry.standard();
        var started = new CountDownLatch(2);
        var workers = ConcurrentHashMap.<Thread>newKeySet();
        registry.register(new AgentFactory.Direct(AgentDescriptor.standard("wait-v1"), () -> (view, rng) -> {
            workers.add(Thread.currentThread());
            started.countDown();
            try {
                new CountDownLatch(1).await(20, TimeUnit.SECONDS);
                return fail("Expected interruption");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Cancelled", stopped);
            }
        }));
        var file = configFile("pairs", Map.of("agentA", "wait-v1", "threads", 2, "blockSize", 1));
        var out = temp.resolve("cancelled");
        var error = new AtomicReference<SimulationException>();
        var flag = new AtomicBoolean();
        Thread controller = Thread.ofPlatform().start(() -> {
            try {
                SimulationRunner.run(file, out, registry);
            } catch (SimulationException stopped) {
                error.set(stopped);
                flag.set(Thread.currentThread().isInterrupted());
            }
        });
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS));
        } finally {
            controller.interrupt();
            assertTrue(controller.join(Duration.ofSeconds(10)));
        }
        assertEquals(130, error.get().code());
        assertTrue(flag.get());
        assertEquals(2, workers.size());
        assertTrue(workers.stream().noneMatch(Thread::isAlive));
        assertEquals(130, Json.number(Json.parse(Files.readAllBytes(out.resolve("failure.json"))), "code"));
        assertFalse(Files.exists(out.resolve("hands.ndjson")));
        verifyCheckpoint(out, 0);
    }

    private Path configFile(String base, Map<String, ?> overrides) throws IOException {
        return Files.writeString(temp.resolve("config.json"), settings(base, overrides));
    }

    private static Map<String, Object> verifyCheckpoint(Path dir, long count) throws IOException {
        var checkpoint = Json.parse(Files.readAllBytes(dir.resolve("checkpoint.json")));
        assertEquals(count, Json.number(checkpoint, "nextBlock"));
        try (var blocks = Files.list(dir.resolve("blocks"))) {
            assertEquals(count, blocks.count());
        }
        Object ref = checkpoint.get("lastBlock");
        for (long i = count - 1; i >= 0; i--) {
            var link = Json.fields(ref, "block");
            assertEquals("blocks/" + i + "/block.json", link.get("file"));
            var path = dir.resolve(Json.string(link, "file"));
            var data = Files.readAllBytes(path);
            assertEquals(Block.hex(Pb1.sha256().digest(data)), link.get("sha256"));
            var info = Json.parse(data);
            assertEquals(i, Json.number(info, "block"));
            for (var entry : Json.fields(info.get("files"), "files").entrySet()) {
                var metadata = Json.fields(entry.getValue(), "file");
                byte[] content = Files.readAllBytes(path.resolveSibling(entry.getKey()));
                assertEquals(content.length, Json.number(metadata, "bytes"));
                assertEquals(Block.hex(Pb1.sha256().digest(content)), metadata.get("sha256"));
            }
            ref = info.get("previous");
        }
        assertNull(ref);
        return checkpoint;
    }
}
