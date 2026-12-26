package io.pokerbaby.simulation;

import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.SeatChips;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import static io.pokerbaby.simulation.Fixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class SummaryTest {
    @Test
    void exactChipTotalsExceedLongWhileCountsDoNot() throws IOException {
        long stack = SeatChips.MAX_INITIAL_STACK;
        var cards = List.of("4d", "2s", "Th", "Jh", "8h", "3c", "Td", "6c", "Ts");
        var state = HandEngine.start(new GameConfig(stack, stack), new HandMeta("all-in", List.of("A", "B")),
                SeatChips.of(stack, stack), 0, Deck.ordered(cards.stream().map(Card::parse).toList()));
        var totals = new Summary();
        totals.settled(state.result().orElseThrow(), 0, 0);
        totals.units++;
        // Double a valid one-hand summary 24 times without playing 16 million identical hands.
        for (int i = 0; i < 24; i++) {
            var copy = new Summary();
            copy.merge(totals);
            totals.merge(copy);
        }
        var config = config(settings("load", Map.of("units", 1L << 24)));
        totals.validate(config, config.units());
        BigInteger expected = BigInteger.valueOf(stack).shiftLeft(24);
        assertTrue(expected.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0);
        var persisted = Json.parse(RunFiles.json(totals.fields()));
        assertEquals(expected.negate(), persisted.get("netA"));
        assertEquals(expected, persisted.get("netB"));
        assertEquals(totals.fields(), Summary.from(persisted).fields());
        assertEquals(config.units(), totals.zeroDecisionHands);
    }

    @Test
    void inconsistentCountsAndNetsAreRejectedBeforePublication() throws IOException {
        var config = config(settings("load", Map.of("units", 1)));
        var totals = new Summary();
        totals.units = totals.hands = totals.winsA = totals.decisions = 1;
        totals.validate(config, 1);
        totals.netA = BigInteger.ONE;
        assertThrows(SimulationException.class, () -> totals.validate(config, 1));
        totals.netB = BigInteger.ONE.negate();
        totals.ties++;
        assertThrows(SimulationException.class, () -> totals.validate(config, 1));
        totals.ties--;
        totals.matchesLimited = 1;
        assertThrows(SimulationException.class, () -> totals.validate(config, 1));
        totals.matchesLimited = 0;
        totals.decisions = 100001;
        assertThrows(SimulationException.class, () -> totals.validate(config, 1));
        totals.decisions = 0;
        assertThrows(SimulationException.class, () -> totals.validate(config, 1));
    }
}
