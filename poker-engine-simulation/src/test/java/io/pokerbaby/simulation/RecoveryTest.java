package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.pokerbaby.simulation.CliTest.cli;
import static io.pokerbaby.simulation.Fixtures.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
class RecoveryTest {
    @TempDir Path temp;

    // Produce real blocks with the normal writer. Either of the two atomic snapshots
    // can survive an interrupted rename. Leave the other files exactly as they were.
    private Path interrupt(String name, String configName, int completed, boolean before,
                           ExperienceSink.Factory sink) throws IOException {
        var config = config(fixture("config/" + configName + ".json"));
        var registry = AgentRegistry.standard();
        var player = new UnitPlayer(config, registry);
        Path dir = temp.resolve(name);
        var lock = RunLock.acquire(dir, true);
        try (lock) {
            var manifest = new RunManifest(dir, config, registry, null, sink);
            manifest.publish("RUNNING");
            try (var writer = new RunOutput(config, dir, manifest)) {
                for (int i = 0; i < completed; i++) {
                    var point = Files.readAllBytes(dir.resolve("checkpoint.json"));
                    writer.accept(Block.at(config, i).play(config, player, dir, null, sink));
                    if (before && i + 1 == completed) Files.write(dir.resolve("checkpoint.json"), point);
                }
            }
        }
        return dir;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sim10BeforeAndAfterCheckpointWithAChangedWorkerCount(boolean before) throws IOException {
        var out = interrupt("recovered", "pairs", 2, before, null);
        long confirmed = before ? 1 : 2;
        var id = read(out, "manifest.json").get("runId");
        var retained = contents(out.resolve("blocks/0"));
        if (before) Files.writeString(out.resolve("blocks/1/hashes.bin"), "truncated");
        Path staged = Files.createDirectory(out.resolve("blocks/.work-2"));
        Files.writeString(staged.resolve("hashes.bin"), "unfinished");
        Files.writeString(staged.resolve(".samples-6-150.tmp"), "unconfirmed");
        Files.writeString(staged.resolve(".write-123.tmp"), "unconfirmed");
        Files.writeString(out.resolve(".write-456.tmp"), "unconfirmed");
        Files.writeString(out.resolve(".hands.tmp"), "truncated");
        Files.writeString(out.resolve("failure.json"), "old failure");
        var result = cli(0, "resume", "--threads", "4", "--out", out.toString());
        assertTrue(result.contains("hands=16 decisions=113"));
        for (String file : List.of("hands.ndjson", "summary.json", "results.sha256")) {
            assertArrayEquals(resource("expected/" + file), Files.readAllBytes(out.resolve(file)), file);
        }
        assertEquals(retained, contents(out.resolve("blocks/0")));
        var manifest = read(out, "manifest.json");
        var checkpoint = read(out, "checkpoint.json");
        assertEquals(id, manifest.get("runId"));
        assertEquals(id, checkpoint.get("runId"));
        assertEquals("COMPLETED", manifest.get("status"));
        assertEquals(4, Json.number(manifest, "threads"));
        assertEquals(4, Json.number(Json.fields(manifest.get("config"), "config"), "threads"));
        assertEquals(3, Json.number(checkpoint, "nextBlock"));
        assertEquals(read(out, "summary.json"), checkpoint.get("summary"));
        var attempts = (List<?>) manifest.get("attempts");
        assertEquals(2, attempts.size());
        var first = Json.fields(attempts.getFirst(), "attempt");
        var last = Json.fields(attempts.getLast(), "attempt");
        assertEquals("INTERRUPTED", first.get("status"));
        assertEquals(1, Json.number(first, "threads"));
        assertEquals("COMPLETED", last.get("status"));
        assertEquals(confirmed, Json.number(last, "fromBlock"));
        for (String file : List.of("failure.json", ".write-456.tmp", ".hands.tmp", "blocks/.work-2")) {
            assertFalse(Files.exists(out.resolve(file)), file);
        }
        var snapshot = contents(out);
        assertTrue(cli(2, "resume", "--out", out.toString()).contains("COMPLETED"));
        assertEquals(snapshot, contents(out));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sample", "match", "pairs-parallel"})
    void restartAtZeroOrAfterLastCompletedBlock(String name) throws IOException {
        var config = Files.write(temp.resolve("in.json"), resource("config/" + name + ".json"));
        var reference = temp.resolve("normal");
        var result = SimulationRunner.run(config, reference);
        int blocks = Math.toIntExact(Json.number(read(reference, "checkpoint.json"), "nextBlock"));
        for (int count : List.of(0, blocks)) {
            var out = interrupt("r" + count, name, count, false, null);
            if (count != 0) {
                for (String file : List.of("hands.ndjson", "summary.json", "results.sha256")) {
                    Files.writeString(out.resolve(file), "old output");
                }
            }
            assertEquals(result, SimulationRunner.resume(out));
            assertFiles(reference, out);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"hashes.bin", "summary.json", "hands.ndjson", "block.json", "experience.ndjson"})
    void sim16CorruptedCommittedByteIsNeverOverwritten(String file) throws IOException {
        var sink = ExperienceSink.ndjson();
        var dir = interrupt("corrupt", "pairs", 2, false, sink);
        var path = dir.resolve("blocks/1/" + file);
        byte[] bytes = Files.readAllBytes(path);
        bytes[0] ^= 0x40;
        Files.write(path, bytes);
        var snapshot = contents(dir);
        var error = assertThrows(SimulationException.class, () ->
                SimulationRunner.resume(dir, 4, AgentRegistry.standard(), null, sink));
        assertEquals(4, error.code());
        assertTrue(error.description().contains("CHECKPOINT_CORRUPT block=1"), error::description);
        assertEquals(snapshot, contents(dir));
        assertFalse(Files.exists(dir.resolve("blocks/2")));
    }

    @Test
    void rejectsConfigurationChangesBeforeTouchingTheCommittedPrefix() throws IOException {
        var out = interrupt("parameters", "pairs", 1, false, null);
        byte[] original = Files.readAllBytes(out.resolve("manifest.json"));
        for (var entry : Map.of("seed", "99", "history", "none", "units", 13, "buttonSeat", 1,
                "bigBlind", 200, "mode", "independent", "blockSize", 2).entrySet()) {
            var saved = Json.parse(original);
            var fields = Json.fields(saved.get("config"), "config");
            fields.put(entry.getKey(), entry.getValue());
            saved.put("config", fields);
            Files.write(out.resolve("manifest.json"), RunFiles.json(saved));
            var snapshot = contents(out);
            assertTrue(cli(5, "resume", "--out", out.toString()).contains("configSha256"));
            assertEquals(snapshot, contents(out));
        }
        for (String key : List.of("revision", "protocol")) {
            var manifest = Json.parse(original);
            manifest.put(key, "different");
            Files.write(out.resolve("manifest.json"), RunFiles.json(manifest));
            assertTrue(cli(5, "resume", "--out", out.toString()).contains(key));
        }
        Files.write(out.resolve("manifest.json"), original);
        var check = read(out, "checkpoint.json");
        var saved = Json.fields(check.get("agentA"), "agentA");
        saved.put("actionVersion", "different");
        check.put("agentA", saved);
        Files.write(out.resolve("checkpoint.json"), RunFiles.json(check));
        assertTrue(cli(5, "resume", "--out", out.toString()).contains("agentA.actionVersion"));
    }

    @Test
    void malformedCheckpointChainAndWrongTotalsFailWithoutStartingNewWork() throws IOException {
        var out = interrupt("chain", "pairs", 2, false, null);
        var checkpoint = out.resolve("checkpoint.json");
        byte[] good = Files.readAllBytes(checkpoint);
        for (String key : List.of("summary", "lastBlock", "nextBlock", "checkpointVersion", "runId", "protocol")) {
            var saved = Json.parse(good);
            switch (key) {
                case "summary", "lastBlock" -> {
                    var item = Json.fields(saved.get(key), key);
                    if (key.equals("summary")) item.put("decisions", 1000);
                    else item.put("file", "../not-a-block");
                    saved.put(key, item);
                }
                case "nextBlock", "checkpointVersion" -> saved.put(key, 9999);
                default -> saved.put(key, "wrong");
            }
            Files.write(checkpoint, RunFiles.json(saved));
            var error = assertThrows(SimulationException.class, () -> SimulationRunner.resume(out));
            assertTrue(error.code() == 4 || error.code() == 5);
            assertTrue(error.description().contains(key), error::description);
            assertFalse(Files.exists(out.resolve("blocks/2")));
        }
        Files.write(checkpoint, good);
        var metadata = out.resolve("blocks/1/block.json");
        var broken = Json.parse(Files.readAllBytes(metadata));
        broken.put("previous", null);
        Files.write(metadata, RunFiles.json(broken));
        assertTrue(cli(4, "resume", "--out", out.toString()).contains("previous"));
    }

    @Test
    void lockExcludesConcurrentResumeAndBadArgumentsHaveNoSideEffects() throws IOException {
        var dir = interrupt("busy", "pairs", 1, false, null);
        var before = contents(dir);
        var lock = RunLock.acquire(dir, false);
        try (lock) {
            assertTrue(cli(2, "resume", "--out", dir.toString()).contains("occupied"));
        }
        for (String count : List.of("0", "-1", "257", "012", "1.5", "9223372036854775807")) {
            cli(2, "resume", "--threads", count, "--out", dir.toString());
        }
        for (String flag : List.of("--seed", "--blockSize", "--config", "--out", "--sampleEvery")) {
            cli(2, "resume", "--out", dir.toString(), flag, "1");
        }
        assertEquals(2, assertThrows(SimulationException.class, () -> SimulationRunner.resume(dir, -1)).code());
        assertEquals(before, contents(dir));
        assertTrue(cli(0, "resume", "--out", dir.toString()).contains("units=8"));
    }

    static Map<String, Object> read(Path directory, String file) throws IOException {
        return Json.parse(Files.readAllBytes(directory.resolve(file)));
    }

    static Map<Path, String> contents(Path dir) throws IOException {
        var result = new HashMap<Path, String>();
        try (var paths = Files.walk(dir)) {
            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                result.put(file, Files.getLastModifiedTime(file) + Block.hex(Pb1.sha256().digest(Files.readAllBytes(file))));
            }
        }
        return result;
    }

    static void assertFiles(Path a, Path b) throws IOException {
        for (String name : List.of("hands.ndjson", "summary.json", "results.sha256")) {
            assertEquals(-1L, Files.mismatch(a.resolve(name), b.resolve(name)), name);
        }
    }
}
