package io.pokerbaby.simulation;

import io.pokerbaby.engine.Deck;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Random;

import static io.pokerbaby.simulation.Fixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class Pb1Test {
    @Test
    void allPairSeedsIncludingNegativeLongsMatchTheReferenceCsv() throws IOException {
        var config = config(fixture("config/pairs.json"));
        var parallel = config(fixture("config/pairs-parallel.json"));
        var sample = config(fixture("config/sample.json"));
        var rows = fixture("expected/pairs.csv").lines().skip(1).toList();
        assertEquals(16, rows.size());
        for (String row : rows) {
            String[] fields = row.split(",");
            long k = Long.parseLong(fields[0]);
            var expected = new Pb1(Long.parseLong(fields[2]), Long.parseLong(fields[3]), Long.parseLong(fields[4]));
            assertEquals(expected, Pb1.seeds(config, k, 0), row);
            assertEquals(expected, Pb1.seeds(parallel, k, 0), row);
            assertEquals(expected, Pb1.seeds(sample, k, 0), row);
        }
    }

    @Test
    void modeUnitAndHandAreSeparateDomains() throws IOException {
        var match = fixture("config/match.json");
        var min = config(match.replace("\"42\"", "\"-9223372036854775808\""));
        assertEquals(new Pb1(-2304100874916965933L, -6594974675975085135L, -8137315287150535386L),
                Pb1.seeds(min, 1, 19));
        assertEquals(new Pb1(6622794866534001354L, 6073158047108338637L, 2974074500839611038L),
                Pb1.seeds(config(match), 0, 0));
        assertEquals(new Pb1(-9152520302050183809L, -419090675458954848L, 1832118358082441225L),
                Pb1.seeds(config(fixture("config/load.json")), 0, 0));
        assertNotEquals(Pb1.seeds(min, 1, 18), Pb1.seeds(min, 1, 19));
        assertNotEquals(Pb1.seeds(min, 0, 19), Pb1.seeds(min, 1, 19));
    }

    @Test
    void replayingAPairRestartsBothStreamsAndTheEntireDeck() throws IOException {
        var seeds = Pb1.seeds(config(fixture("config/pairs.json")), 0, 0);
        var first = seeds.streams();
        var second = seeds.streams();
        assertNotSame(first.a(), first.b());
        assertNotSame(first.a(), second.a());
        assertNotSame(first.b(), second.b());
        var originalDeck = Deck.shuffled(seeds.deck());
        assertEquals(52, originalDeck.remaining());
        assertEquals(new Random(2381849915917846607L).nextLong(), first.a().nextLong());
        for (int i = 0; i < 128; i++) first.a().nextDouble();
        assertEquals(new Random(2381849915917846607L).nextLong(), second.a().nextLong());
        Random expectedB = new Random(-5750128359138382341L);
        for (int i = 0; i < 10; i++) {
            long expected = expectedB.nextLong();
            assertEquals(expected, first.b().nextLong());
            assertEquals(expected, second.b().nextLong());
        }
        assertEquals(originalDeck, Deck.shuffled(seeds.deck()));
    }
}
