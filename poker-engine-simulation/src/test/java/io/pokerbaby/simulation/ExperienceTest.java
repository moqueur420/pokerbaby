package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.agents.ModelInput;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.HandEvent;
import io.pokerbaby.engine.json.HandHistoryJson;
import org.junit.jupiter.api.Test;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.pokerbaby.simulation.Fixtures.*;
import static io.pokerbaby.simulation.TestModel.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class ExperienceTest {
    @TempDir Path temp;

    private static final class Capture implements ExperienceSink {
        final List<DecisionSample> samples = new ArrayList<>();
        final List<HandEnd> ends = new ArrayList<>();
        final NdjsonExperience files = new NdjsonExperience();
        boolean closed;

        @Override public String decision(DecisionSample sample) {
            assertFalse(closed);
            samples.add(sample);
            return files.decision(sample);
        }

        @Override public String handEnd(HandEnd end) {
            assertFalse(closed);
            ends.add(end);
            return files.handEnd(end);
        }

        @Override public void close() {
            assertFalse(closed);
            closed = true;
        }
    }

    @Test
    void sim14EveryDecisionAndRewardMatchesAppendixAWithoutChangingPublishedResults() throws IOException {
        var input = Files.write(temp.resolve("pairs.json"), resource("config/pairs.json"));
        var plain = temp.resolve("plain");
        var tracked = temp.resolve("tracked");
        var expected = SimulationRunner.run(input, plain);
        var captures = new ArrayList<Capture>();
        var factory = new ExperienceSink.Factory("capture-v1", Map.of("unit", "chips"), block -> {
            assertEquals(captures.size(), block);
            var capture = new Capture();
            captures.add(capture);
            return capture;
        });
        var result = SimulationRunner.run(input, tracked, AgentRegistry.standard(), null, factory);
        assertEquals(expected, result);
        for (String file : List.of("hands.ndjson", "summary.json", "results.sha256")) {
            for (Path dir : List.of(plain, tracked)) {
                assertArrayEquals(resource("expected/" + file), Files.readAllBytes(dir.resolve(file)));
            }
        }
        try (var files = Files.walk(plain)) {
            assertFalse(files.anyMatch(file -> file.endsWith(ExperienceFile.NAME)));
        }
        assertEquals(3, captures.size());
        assertTrue(captures.stream().allMatch(c -> c.closed));
        var samples = captures.stream().flatMap(c -> c.samples.stream()).toList();
        var ends = captures.stream().flatMap(c -> c.ends.stream()).toList();
        assertEquals(113, samples.size());
        assertEquals(52, samples.stream().filter(s -> s.player().equals("A")).count());
        assertEquals(61, samples.stream().filter(s -> s.player().equals("B")).count());
        assertEquals(16, ends.size());
        assertEquals(-0.5, ends.getFirst().rewardA());
        assertEquals(90.52, ends.get(1).rewardA());

        var reference = fixture("expected/hands.ndjson").lines().toList();
        var csv = fixture("expected/pairs.csv").lines().skip(1).toList();
        int offset = 0;
        var ordered = new StringBuilder();
        var encoder = new NdjsonExperience();
        for (int i = 0; i < reference.size(); i++) {
            var history = HandHistoryJson.readCompleted(reference.get(i).getBytes(UTF_8));
            var row = csv.get(i).split(",");
            var end = ends.get(i);
            assertEquals(Long.parseLong(row[0]), end.unit());
            assertEquals(Integer.parseInt(row[1]), end.leg());
            assertEquals(0, end.handIndex());
            assertEquals("A", history.header().meta().playerId(end.seatA()));
            assertEquals("B", history.header().meta().playerId(end.seatB()));
            assertEquals(history.header().startingStacks(), end.initialStacks());
            assertEquals(Long.parseLong(row[5]), end.finalStacks().get(0));
            assertEquals(Long.parseLong(row[6]), end.finalStacks().get(1));
            assertEquals(Long.parseLong(row[7]), end.netA());
            assertEquals(0, end.netA() + end.netB());
            assertEquals(0d, end.rewardA() + end.rewardB());
            assertTrue(end.complete());

            var actions = history.events().stream().filter(HandEvent.ActionTaken.class::isInstance)
                    .map(HandEvent.ActionTaken.class::cast).toList();
            assertEquals(Integer.parseInt(row[8]), actions.size());
            for (int j = 0; j < actions.size(); j++) {
                var sample = samples.get(offset++);
                assertEquals(end.unit(), sample.unit());
                assertEquals(end.leg(), sample.leg());
                assertEquals(0, sample.handIndex());
                assertEquals(j, sample.decisionIndex());
                assertEquals(actions.get(j).action(), sample.action());
                assertEquals(actions.get(j).seat(), sample.seat());
                assertEquals(history.header().meta().playerId(sample.seat()), sample.player());
                assertEquals(sample.player().equals("A") ? "random-v1" : "calling-v1", sample.descriptor().agentId());
                assertTrue(sample.model().isEmpty());
                assertEquals(sample.observation().legalActions(), sample.legalActions());
                assertEquals(j, sample.observation().history().stream().filter(HandEvent.ActionTaken.class::isInstance)
                        .count());
                assertTrue(sample.observation().history().stream().noneMatch(event ->
                        event instanceof HandEvent.DealHole hole && hole.seat() != sample.seat()));
                ordered.append(encoder.decision(sample)).append('\n');
            }
            ordered.append(encoder.handEnd(end)).append('\n');
        }
        assertEquals(113, offset);
        assertEquals(ordered.toString(), confirmed(tracked));
        var manifest = fields(tracked.resolve("manifest.json"));
        var checkpoint = fields(tracked.resolve("checkpoint.json"));
        assertEquals(manifest.get("runId"), checkpoint.get("runId"));
        assertEquals(factory.fields(), manifest.get("experience"));
        assertEquals(factory.fields(), checkpoint.get("experience"));
        var replay = new ByteArrayOutputStream();
        SimulationRunner.reproduce(tracked, 0, replay);
        assertEquals(ordered.toString(), confirmed(tracked));
        assertEquals(3, captures.size());
    }

    @Test
    void sim15ExactInputAndMaskedChoiceUnaffectedByHiddenOrFutureCards() throws IOException {
        var input = config(settings("pairs", Map.of("agentA", MODEL.agentId(), "mode", "independent", "units", 1)));
        var seen = new AtomicReference<ModelInput>();
        var model = new TestModel(rows -> {
            var request = rows.getFirst();
            seen.set(request.input());
            return List.of(new BatchEvaluator.Reply(request.requestId(), selected(request.input(), 0)));
        });
        String expected = null;
        for (String deck : List.of("Ad As Ac Kh 7c 5d Js Kc Qs", "2c As 3d Kh Tc 6d 8h 4h 6s")) {
            var cards = java.util.Arrays.stream(deck.split(" ")).map(Card::parse).toList();
            var player = new UnitPlayer(input, registry(), seed -> Deck.ordered(cards));
            var capture = new Capture();
            var out = Files.createTempDirectory(temp, "capture");
            playerBlock(input, player, model, out, capture);
            assertEquals(1, capture.samples.size());
            assertEquals(1, capture.ends.size());
            var sample = capture.samples.getFirst();
            assertEquals(MODEL, sample.descriptor());
            assertEquals(Action.fold(), sample.action());
            var choice = sample.model().orElseThrow();
            assertSame(seen.get(), choice.input());
            assertSame(sample.observation(), choice.input().features());
            assertEquals(List.of(Card.parse("As"), Card.parse("Kh")), sample.observation().holeCards());
            assertTrue(sample.observation().board().isEmpty());
            assertEquals(List.of(true, false, true, true, true), choice.input().mask());
            assertEquals(Action.raiseTo(200), choice.input().action(3));
            assertEquals(Action.raiseTo(10000), choice.input().action(4));
            assertEquals(0, choice.index());
            assertEquals(-0.25, choice.logProb().orElseThrow());
            assertEquals(0.75, choice.value().orElseThrow());
            String actual = Files.readString(out.resolve(ExperienceFile.NAME));
            assertTrue(actual.contains("\"logProb\":-0.25,\"value\":0.75"));
            assertFalse(actual.contains("seed"));
            assertFalse(actual.contains("requestId"));
            if (expected != null) assertEquals(expected, actual);
            expected = actual;
        }
    }

    private static void playerBlock(RunConfig input, UnitPlayer player, TestModel model, Path out, Capture capture)
            throws IOException {
        var factory = new ExperienceSink.Factory("capture-v1", Map.of(), block -> capture);
        try (var file = new ExperienceFile(out, 0, factory, Pb1.sha256());
             var batches = new BatchService(model.options(8), input)) {
            player.recording(file).play(0, 1, new Summary(), (unit, history) -> {}, batches);
        }
    }

    @Test
    void allHistoryModesCollectEveryActionAndAnAutomaticHandHasOnlyAnEnd() throws IOException {
        var input = temp.resolve("in.json");
        var factory = ExperienceSink.ndjson();
        String reference = null;
        for (String mode : List.of("all", "sample", "none")) {
            Files.writeString(input, settings(mode.equals("sample") ? "sample" : "pairs",
                    Map.of("history", mode, "threads", 4, "blockSize", 2)));
            var target = temp.resolve(mode);
            SimulationRunner.run(input, target, AgentRegistry.standard(), null, factory);
            String records = confirmed(target);
            assertFalse(records.contains("\"model\""));
            assertEquals(129, records.lines().count());
            if (reference != null) assertEquals(reference, records);
            reference = records;
        }
        Files.writeString(input, settings("match", Map.of("units", 1, "stacks", List.of(50, 100))));
        var out = temp.resolve("automatic");
        var result = SimulationRunner.run(input, out, AgentRegistry.standard(), new TestModel().options(8), factory);
        assertEquals(0, result.decisions());
        assertEquals(1, result.hands());
        var lines = confirmed(out).lines().toList();
        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().startsWith("{\"type\":\"end\""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"open", "decision", "invalid", "end", "close"})
    void failedOrInvalidRecordsLeaveTheCheckpointUnchangedAndRedactPrivateData(String phase) throws IOException {
        var config = Files.write(temp.resolve("cfg.json"), resource("config/pairs.json"));
        var closed = new AtomicInteger();
        var factory = new ExperienceSink.Factory("test", Map.of(), block -> {
            if (phase.equals("open")) throw new IOException("private cards");
            return new ExperienceSink() {
                @Override public String decision(DecisionSample sample) throws IOException {
                    if (phase.equals("decision")) throw new IOException("private cards");
                    if (phase.equals("invalid")) return "{}\n{\"private cards\": 0}";
                    return "{}";
                }

                @Override public String handEnd(HandEnd end) {
                    if (phase.equals("end")) throw new IllegalStateException("private cards");
                    return "{}";
                }

                @Override public void close() throws IOException {
                    closed.incrementAndGet();
                    if (phase.equals("close")) throw new IOException("private cards");
                }
            };
        });
        Path out = temp.resolve("error");
        var error = assertThrows(SimulationException.class, () ->
                SimulationRunner.run(config, out, AgentRegistry.standard(), null, factory));
        assertEquals(5, error.code());
        assertEquals(phase.equals("open") ? 0 : 1, closed.get());
        assertTrue(confirmed(out).isEmpty());
        assertFalse(Files.readString(out.resolve("failure.json")).contains("private cards"));
        assertFalse(Files.exists(out.resolve("blocks/0")));
        assertFalse(Files.exists(out.resolve("blocks/.work-0")));
    }

    @Test
    void largeRecordsSpillOnlyInsideTheirBlockAndCloseBeforeCommit() throws IOException {
        var input = Files.writeString(temp.resolve("in.json"), settings("pairs", Map.of("units", 1)));
        String line = "{\"padded\":\"" + "a".repeat(70000) + "\"}";
        var factory = new ExperienceSink.Factory("large", Map.of(), block -> new ExperienceSink() {
            @Override public String decision(DecisionSample sample) { return line; }
            @Override public String handEnd(HandEnd end) { return "{}"; }
        });
        var target = temp.resolve("large");
        var result = SimulationRunner.run(input, target, AgentRegistry.standard(), null, factory);
        assertEquals(result.decisions(), confirmed(target).lines().filter(line::equals).count());
        try (var files = Files.walk(target)) {
            assertFalse(files.anyMatch(file -> file.getFileName().toString().startsWith(".samples-")));
        }
    }

    private static Map<String, Object> fields(Path file) throws IOException {
        return Json.parse(Files.readAllBytes(file));
    }

    static String confirmed(Path out) throws IOException {
        var checkpoint = fields(out.resolve("checkpoint.json"));
        var data = new StringBuilder();
        for (long block = 0; block < Json.number(checkpoint, "nextBlock"); block++) {
            Path dir = out.resolve("blocks/" + block);
            var parts = Json.fields(fields(dir.resolve("block.json")).get("files"), "files");
            var part = Json.fields(parts.get(ExperienceFile.NAME), ExperienceFile.NAME);
            byte[] bytes = Files.readAllBytes(dir.resolve(ExperienceFile.NAME));
            assertEquals(bytes.length, Json.number(part, "bytes"));
            assertEquals(Block.hex(Pb1.sha256().digest(bytes)), part.get("sha256"));
            data.append(new String(bytes, UTF_8));
        }
        return data.toString();
    }
}
