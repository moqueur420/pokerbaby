package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.engine.json.HandHistoryJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static io.pokerbaby.simulation.Fixtures.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
class BlockSchedulerTest {
    @TempDir Path temp;

    @Test
    void delayBlockZeroUntilBothOtherBlocksAreComplete() throws IOException {
        var config = config(settings("pairs", Map.of("mode", "independent", "units", 10, "blockSize", 4, "threads", 3)));
        var registry = AgentRegistry.standard();
        var player = new UnitPlayer(config, registry);
        var allStarted = new CountDownLatch(3);
        var finishedLater = new CountDownLatch(2);
        var workers = ConcurrentHashMap.<Thread>newKeySet();
        var publication = new ArrayList<Block>();
        var owner = Thread.currentThread();
        var manifest = new RunManifest(temp, config, registry);
        try (var output = new RunOutput(config, temp, manifest)) {
            new BlockScheduler().run(config, block -> {
                workers.add(Thread.currentThread());
                allStarted.countDown();
                await(allStarted);
                if (block.number() == 0) await(finishedLater);
                var result = block.play(config, player, temp);
                if (block.number() != 0) finishedLater.countDown();
                return result;
            }, result -> {
                assertSame(owner, Thread.currentThread());
                assertEquals(0, finishedLater.getCount());
                publication.add(result.block());
                output.accept(result);
                var checkpoint = Json.parse(Files.readAllBytes(temp.resolve("checkpoint.json")));
                assertEquals(publication.size(), Json.number(checkpoint, "nextBlock"));
                var totals = Json.fields(checkpoint.get("summary"), "summary");
                assertEquals(result.block().to(), Json.number(totals, "units"));
            });
            assertEquals(10, output.finish().hands());
        }
        assertEquals(3, workers.size());
        assertFalse(workers.contains(owner));
        assertEquals(List.of(new Block(0, 0, 4), new Block(1, 4, 8), new Block(2, 8, 10)), publication);
        var lines = Files.readAllLines(temp.resolve("hands.ndjson"));
        assertEquals(10, lines.size());
        for (int k = 0; k < lines.size(); k++) {
            var history = HandHistoryJson.readCompleted(lines.get(k).getBytes(UTF_8));
            assertEquals("independent-" + k + "-0-0", history.header().meta().handId());
        }
    }

    @Test
    void completedButUncommittedBlocksCountAgainstTheWindow() throws IOException {
        var config = config(settings("pairs", Map.of("units", 40, "threads", 2, "blockSize", 1)));
        var committed = new AtomicLong();
        var threeOtherBlocks = new CountDownLatch(3);
        var started = ConcurrentHashMap.<Long>newKeySet();
        new BlockScheduler().run(config, block -> {
            assertTrue(started.add(block.number()));
            assertTrue(block.number() < committed.get() + 2 * config.threads());
            if (block.number() == 0) {
                await(threeOtherBlocks);
                assertEquals(Set.of(0L, 1L, 2L, 3L), started);
            } else {
                threeOtherBlocks.countDown();
            }
            return new Block.Prepared(block, new Summary(), Map.of());
        }, prepared -> assertEquals(committed.getAndIncrement(), prepared.block().number()));
        assertEquals(40, committed.get());
        assertEquals(40, started.size());
    }

    @Test
    void firstFailureCancelsAnEarlierBlockedWorkerWithoutWaitingForItsResult() throws IOException {
        var config = config(settings("pairs", Map.of("threads", 2, "blockSize", 1)));
        var entered = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        var expected = new SimulationException(3, "Agent failed", null);
        var error = assertThrows(SimulationException.class, () -> new BlockScheduler().run(config, block -> {
            if (block.number() == 0) {
                entered.countDown();
                try {
                    if (new CountDownLatch(1).await(10, TimeUnit.SECONDS)) fail();
                    return fail("Blocked worker was not interrupted");
                } catch (InterruptedException stopped) {
                    interrupted.set(true);
                    throw new IOException("Cancellation must not mask original error", stopped);
                }
            }
            await(entered);
            if (block.number() != 1) return fail("New work started after an error");
            throw expected;
        }, result -> fail("No completed blocks")));
        assertSame(expected, error);
        assertTrue(interrupted.get());
    }

    @Test
    void invalidPositionOrChecksumNeverAdvancesTheCheckpoint() throws IOException {
        var config = config(fixture("config/pairs.json"));
        var registry = AgentRegistry.standard();
        var player = new UnitPlayer(config, registry);
        try (var output = new RunOutput(config, temp, new RunManifest(temp, config, registry))) {
            var wrong = new Block.Prepared(new Block(0, 0, 1), new Summary(), Map.of());
            assertEquals(4, assertThrows(SimulationException.class, () -> output.accept(wrong)).code());
            var block = Block.at(config, 0);
            var valid = block.play(config, player, temp);
            var path = block.staging(temp).resolve("hashes.bin");
            byte[] data = Files.readAllBytes(path);
            data[0] ^= 1;
            Files.write(path, data);
            var error = assertThrows(SimulationException.class, () -> output.accept(valid));
            assertEquals(4, error.code());
            assertTrue(error.getMessage().contains("hashes.bin"));
        }
        assertFalse(Files.exists(temp.resolve("blocks/0")));
        var checkpoint = Json.parse(Files.readAllBytes(temp.resolve("checkpoint.json")));
        assertEquals(0, Json.number(checkpoint, "nextBlock"));
        assertNull(checkpoint.get("lastBlock"));
        assertThrows(IllegalArgumentException.class, () -> Block.at(config, -1));
        assertThrows(ArithmeticException.class, () -> Block.at(config, Long.MAX_VALUE));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "Expected worker did not run");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            fail(failure);
        }
    }
}
