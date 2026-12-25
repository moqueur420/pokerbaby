package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.json.HandHistoryJson;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;

import static io.pokerbaby.simulation.Fixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class ReferenceTest {
    @Test
    void appendixAFromSeedToAllThreeFiles() throws IOException {
        var config = config(fixture("config/pairs.json"));
        assertEquals(new Pb1(6117837455212919146L, 2381849915917846607L, -5750128359138382341L),
                Pb1.seeds(config, 0, 0));
        var totals = new Summary();
        var player = new UnitPlayer(config, AgentRegistry.standard());
        var lines = new ByteArrayOutputStream();
        var digest = Pb1.sha256();
        for (long k = 0; k < config.units(); k++) {
            player.play(k, totals, (unit, history) -> {
                var bytes = HandHistoryJson.write(history);
                lines.writeBytes(bytes);
                lines.write('\n');
                digest.update(Pb1.sha256().digest(bytes));
            });
        }
        totals.validate(config, 8);
        assertArrayEquals(resource("expected/hands.ndjson"), lines.toByteArray());
        assertEquals(fixture("expected/summary.json"), Json.encode(totals.fields()) + "\n");
        assertEquals(fixture("expected/results.sha256"), HexFormat.of().formatHex(digest.digest()) + "\n");
    }

    @Test
    void limitAndAutomaticWinHaveDifferentOutcomes() throws IOException {
        String input = fixture("config/match.json").replace("random-v1", "calling-v1")
                .replace("\"maxHandsPerMatch\": 1000", "\"maxHandsPerMatch\": 1");
        var config = config(input);
        var player = new UnitPlayer(config, AgentRegistry.standard());
        var totals = new Summary();
        for (int k = 0; k < 2; k++) player.play(k, totals, (unit, h) -> assertEquals(unit, h.header().buttonSeat()));
        totals.validate(config, 2);
        assertEquals(2, totals.matchesLimited);
        assertEquals(2, totals.hands);
        assertEquals(16, totals.decisions);
        assertEquals(2, totals.showdowns);

        var fields = Json.parse(input.getBytes(StandardCharsets.UTF_8));
        fields.put("units", java.math.BigInteger.ONE);
        fields.put("stacks", List.of(java.math.BigInteger.valueOf(50), java.math.BigInteger.valueOf(100)));
        var cards = List.of("4d", "2s", "Th", "Jh", "8h", "3c", "Td", "6c", "Ts")
                .stream().map(Card::parse).toList();
        var auto = new UnitPlayer(RunConfig.parse(fields), AgentRegistry.standard(), seed -> Deck.ordered(cards));
        var result = new Summary();
        var reference = HandHistoryJson.readCompleted(resource("valid/automatic.json"));
        auto.play(0, result, (unit, h) -> {
            assertEquals("match-0-h1", h.header().meta().handId());
            assertEquals(reference.events(), h.events());
        });
        result.validate(RunConfig.parse(fields), 1);
        assertEquals(1, result.zeroDecisionHands);
        assertEquals(0, result.decisions);
        assertEquals(1, result.matchesWonB);
        assertEquals(0, result.matchesLimited);
    }
}
