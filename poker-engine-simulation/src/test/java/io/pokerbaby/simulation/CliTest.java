package io.pokerbaby.simulation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.pokerbaby.simulation.Fixtures.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class CliTest {
    @TempDir Path temp;

    @Test
    void runAndReproduceAreByteExactAndTheManifestIsSeparate() throws IOException {
        var config = Files.write(temp.resolve("pairs.json"), resource("config/pairs.json"));
        var out = Files.createDirectory(temp.resolve("результаты матча"));
        String result = cli(0, "run", "--out", out.toString(), "--config", config.toString());
        assertTrue(result.startsWith("units=8 hands=16 decisions=113"));
        for (String file : List.of("hands.ndjson", "summary.json", "results.sha256")) {
            assertArrayEquals(resource("expected/" + file), Files.readAllBytes(out.resolve(file)), file);
        }
        var manifest = Json.parse(Files.readAllBytes(out.resolve("manifest.json")));
        assertEquals("PB1", manifest.get("protocol"));
        assertEquals(Json.parse(Files.readAllBytes(config)), manifest.get("config"));
        assertEquals("COMPLETED", manifest.get("status"));
        assertEquals(1, Json.number(manifest, "threads"));
        assertTrue(Json.number(manifest, "durationMillis") >= 0);
        assertDoesNotThrow(() -> Instant.parse(Json.string(manifest, "startedAt")));
        assertDoesNotThrow(() -> Instant.parse(Json.string(manifest, "finishedAt")));
        assertEquals(System.getProperty("java.runtime.version"), manifest.get("jdk"));
        assertTrue(Json.string(manifest, "os").contains(System.getProperty("os.name")));
        assertEquals(fixture("pokerbaby-revision.txt").strip(), manifest.get("revision"));
        assertEquals(Map.of("agentId", "random-v1", "observationVersion", "player-view-v1",
                "actionVersion", "core-action-v1"), manifest.get("agentA"));
        assertEquals("calling-v1", Json.fields(manifest.get("agentB"), "agentB").get("agentId"));
        assertEquals(Map.of("mode", "none"), manifest.get("experience"));
        assertEquals(Map.of("mode", "none"), manifest.get("batch"));
        assertFalse(Files.exists(out.resolve("failure.json")));

        var before = snapshot(out);
        String unit = cli(0, "reproduce", "--out", out.toString(), "--unit", "0");
        assertEquals(fixture("expected/hands.ndjson").lines().limit(2).collect(Collectors.joining("\n", "", "\n")), unit);
        for (String bad : List.of("-1", "8", "00", "1.5", "+1", "9223372036854775808")) {
            assertTrue(cli(2, "reproduce", "--unit", bad, "--out", out.toString()).contains("unit"));
        }
        assertTrue(cli(2, "run", "--config", config.toString(), "--out", out.toString()).contains("occupied"));
        assertEquals(before, snapshot(out));
    }

    @Test
    void samplesIncludeWholePairsAndNoneStillHashesAndReproducesEveryHand() throws IOException {
        String expected = fixture("expected/hands.ndjson");
        var sample = temp.resolve("sample");
        var none = temp.resolve("none");
        var a = SimulationRunner.run(Files.write(temp.resolve("sample.json"), resource("config/sample.json")), sample);
        var b = SimulationRunner.run(Files.writeString(temp.resolve("none.json"),
                settings("pairs", Map.of("history", "none", "blockSize", 1))), none);
        assertEquals(a, b);
        assertEquals(16, a.hands());
        assertEquals(113, a.decisions());
        assertEquals(fixture("expected/results.sha256").strip(), a.resultsSha256());
        var lines = expected.lines().toList();
        var selected = new StringBuilder();
        for (int k = 0; k < 8; k++) {
            String pair = lines.get(2 * k) + "\n" + lines.get(2 * k + 1) + "\n";
            if (k % 3 == 0) selected.append(pair);
            var buffer = new ByteArrayOutputStream();
            SimulationRunner.reproduce(none, k, buffer);
            assertEquals(pair, buffer.toString(UTF_8));
            assertEquals(64, Files.size(none.resolve("blocks/" + k + "/hashes.bin")));
        }
        assertEquals(selected.toString(), Files.readString(sample.resolve("hands.ndjson")));
        try (var files = Files.walk(none)) {
            assertTrue(files.noneMatch(path -> path.endsWith("hands.ndjson")));
        }
        for (var dir : List.of(sample, none)) {
            assertArrayEquals(resource("expected/summary.json"), Files.readAllBytes(dir.resolve("summary.json")));
            assertArrayEquals(resource("expected/results.sha256"), Files.readAllBytes(dir.resolve("results.sha256")));
        }
    }

    @Test
    void reproduceRestartsMatchAtFirstHand() throws IOException {
        Path config = Files.write(temp.resolve("match.json"), resource("config/match.json"));
        Path dir = temp.resolve("match");
        SimulationRunner.run(config, dir);
        String expected = Files.readAllLines(dir.resolve("hands.ndjson")).stream()
                .filter(line -> line.contains("\"handId\":\"match-1-")).collect(Collectors.joining("\n", "", "\n"));
        assertTrue(expected.contains("match-1-h1\""));
        assertEquals(expected, cli(0, "reproduce", "--unit", "1", "--out", dir.toString()));
    }

    @Test
    void errorsRejectOptionsBeforeSideEffects() throws IOException {
        for (var args : List.of(new String[0], new String[]{"unknown"},
                new String[]{"run", "--config", "x", "--config", "y"},
                new String[]{"verify", "--input", "  "}, new String[]{"verify", "--in", "x"},
                new String[]{"reproduce", "--out", "a", "--unit", "--out"},
                new String[]{"run", "--config", "abc", "--out"})) {
            assertTrue(cli(2, args).contains("Usage"));
        }
        Path out = temp.resolve("run");
        Path config = temp.resolve("bad.json");
        cli(5, "run", "--config", config.toString(), "--out", out.toString());
        Files.writeString(config, settings("pairs", Map.of("agentA", "not-registered")));
        assertTrue(cli(2, "run", "--config", config.toString(), "--out", out.toString()).contains("agentA"));
        Files.writeString(config, settings("pairs", Map.of("units", Long.MAX_VALUE)));
        assertTrue(cli(2, "run", "--config", config.toString(), "--out", out.toString()).contains("units"));
        assertFalse(Files.exists(out));
        Files.write(config, resource("config/pairs.json"));
        Files.writeString(out, "preserve");
        cli(2, "run", "--config", config.toString(), "--out", out.toString());
        assertEquals("preserve", Files.readString(out));
        cli(5, "verify", "--input", temp.resolve("missing.json").toString());
    }

    private static Map<Path, String> snapshot(Path dir) throws IOException {
        var result = new java.util.HashMap<Path, String>();
        try (var paths = Files.walk(dir)) {
            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                result.put(file, Files.getLastModifiedTime(file) + Block.hex(Pb1.sha256().digest(Files.readAllBytes(file))));
            }
        }
        return result;
    }

    static String cli(int expected, String... args) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int status = SimulationCli.execute(args, new PrintStream(out, true, UTF_8), new PrintStream(err, true, UTF_8));
        assertEquals(expected, status, err::toString);
        assertEquals(0, (status == 0 ? err : out).size());
        String text = (status == 0 ? out : err).toString(UTF_8);
        assertFalse(text.isBlank());
        return text;
    }
}
