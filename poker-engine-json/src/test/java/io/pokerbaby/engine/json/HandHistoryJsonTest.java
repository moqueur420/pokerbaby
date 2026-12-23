package io.pokerbaby.engine.json;

import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandEvent;
import io.pokerbaby.engine.HandHistory;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.HandReplayer;
import io.pokerbaby.engine.ReplayException;
import io.pokerbaby.engine.SeatChips;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;

import static io.pokerbaby.engine.json.HandHistoryJson.*;
import static io.pokerbaby.engine.json.HistoryFormatException.Code.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class HandHistoryJsonTest {
    static byte[] fixture(String name) {
        try (var stream = HandHistoryJsonTest.class.getResourceAsStream("/" + name)) {
            return Objects.requireNonNull(stream, name).readAllBytes();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    @Test
    @DisplayName("J-01: histories produced by the engine before and after each decision")
    void liveHistories() {
        for (int seed = 0; seed < 256; seed++) {
            var meta = new HandMeta("live-" + seed, List.of("Alice", "Bob"));
            var state = HandEngine.start(GameConfig.DEFAULT, meta, SeatChips.of(100 + seed, 10_000),
                    seed % 2, Deck.shuffled(seed));
            while (!state.isComplete()) {
                var history = state.history();
                assertEquals(history, read(write(history)));
                var legal = HandEngine.legalActions(state);
                var action = legal.canCheck() ? Action.check() : Action.call();
                state = HandEngine.apply(state, state.actingSeat().orElseThrow(), action);
            }
            var history = state.history();
            var bytes = write(history);
            assertEquals(history, readCompleted(bytes));
            assertArrayEquals(bytes, write(read(bytes)));
            for (int seat = 0; seat < 2; seat++) {
                assertEquals(history.forPlayer(seat), readCompleted(writeForPlayer(history, seat)));
            }
        }
    }

    @ParameterizedTest
    @DisplayName("J-01, J-02, J-03, J-08, J-09: canonical examples and replay")
    @CsvSource({
            "spec,      13, 10250,  9750, true,  true",
            "fold,       8,  9950, 10050, true,  true",
            "player0,    7,  9950, 10050, true,  true",
            "decision,   5,  9950,  9900, false, false",
            "automatic, 12,     0,   150, true,  true",
            "unknown,   10,     0,   150, true,  false",
            "tie,       23, 10000, 10000, true,  true"
    })
    void canonical(String name, int steps, long first, long second, boolean complete, boolean verified) {
        byte[] source = fixture("valid/" + name + ".json");
        HandHistory history = read(source);
        var replay = HandReplayer.replay(history);
        assertEquals(steps, replay.steps().size());
        assertEquals(SeatChips.of(first, second), replay.lastSnapshot().stacks());
        assertEquals(verified, replay.outcomeVerified());
        assertEquals(complete, replay.lastSnapshot().isComplete());
        if (complete) {
            assertEquals(history, readCompleted(source));
            assertEquals(0, replay.lastSnapshot().pot());
        } else {
            assertTrue(replay.lastSnapshot().decisionPoint());
            assertEquals(INCOMPLETE_HAND, assertThrows(HistoryFormatException.class, () -> readCompleted(source)).code());
        }
        assertArrayEquals(source, write(history));
        assertArrayEquals(source, write(history));
        assertEquals(history, read(write(history)));
        for (int seat = 0; seat < 2; seat++) {
            byte[] filtered = writeForPlayer(history, seat);
            assertEquals(history.forPlayer(seat), read(filtered));
            assertArrayEquals(filtered, write(read(filtered)));
        }
        assertArrayEquals(source, write(history));
    }

    @ParameterizedTest
    @DisplayName("J-04–J-07, J-09: first error including path and event number")
    @CsvFileSource(resources = "/expected/errors.csv", numLinesToSkip = 1)
    void invalid(String name, HistoryFormatException.Code code, String path, Integer event) {
        byte[] bytes = fixture(name);
        var error = assertThrows(HistoryFormatException.class, () -> read(bytes));
        assertEquals(code, error.code());
        assertEquals(path, error.path());
        assertEquals(event == null ? OptionalInt.empty() : OptionalInt.of(event), error.eventNumber());
        if (code == INVALID_HISTORY) {
            assertEquals(event.intValue(), assertInstanceOf(ReplayException.class, error.getCause()).eventNumber());
        }
        assertEquals(code, assertThrows(HistoryFormatException.class, () -> readCompleted(bytes)).code());
    }

    @Test
    @DisplayName("J-01: every reference hand from the paired series is canonical")
    void pairs() {
        var lines = new String(fixture("expected/hands.ndjson"), UTF_8).lines().toList();
        assertEquals(16, lines.size());
        for (String line : lines) {
            byte[] bytes = line.getBytes(UTF_8);
            assertArrayEquals(bytes, write(readCompleted(bytes)));
        }
        assertArrayEquals(fixture("valid/tie.json"), lines.get(14).getBytes(UTF_8));
    }

    @Test
    @DisplayName("J-02: spec §6.3, the refund precedes the payment")
    void spec() {
        var events = readCompleted(fixture("valid/spec.json")).events();
        assertEquals(new HandEvent.ReturnUncalled(0, 300), events.get(10));
        assertEquals(new HandEvent.Payout(0, 500), events.get(11));
        assertArrayEquals(fixture("valid/player0.json"), writeForPlayer(read(fixture("valid/fold.json")), 0));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    @DisplayName("J-03: private cards become visible only on public reveal")
    void visibility(int seat) {
        HandHistory tie = readCompleted(fixture("valid/tie.json"));
        var replay = HandReplayer.replay(readCompleted(writeForPlayer(tie, seat)));
        boolean shown = false;
        for (var step : replay.steps()) {
            if (step.event().orElse(null) instanceof HandEvent.Showdown s && s.seat() != seat) shown = true;
            assertEquals(shown, !step.snapshot().holeCards().get(1 - seat).isEmpty());
        }
        assertTrue(shown);
        var midway = replay.steps().get(replay.steps().size() - 2).snapshot();
        assertFalse(midway.isComplete());
        assertEquals(8674, midway.pot());
        assertEquals(20_000, midway.stacks().total() + midway.pot());
        assertEquals(0, replay.lastSnapshot().pot());
        assertTrue(replay.outcomeVerified());
        var missing = assertThrows(HistoryFormatException.class, () -> write(midway.history()));
        assertEquals(INVALID_HISTORY, missing.code());
        assertEquals(OptionalInt.of(21), missing.eventNumber());
    }

    @ParameterizedTest
    @CsvSource({"0,0", "0,1", "0,2", "0,3", "1,1", "1,3", "2,2", "2,3", "3,3"})
    @DisplayName("J-03: all nine combinations of private and revealed hands")
    void partialShowdown(int privateMask, int revealMask) {
        var full = readCompleted(fixture("valid/tie.json"));
        var history = new HandHistory(full.header(), full.events().stream()
                .filter(e -> !(e instanceof HandEvent.DealHole h) || (privateMask & 1 << h.seat()) != 0)
                .filter(e -> !(e instanceof HandEvent.Showdown s) || (revealMask & 1 << s.seat()) != 0).toList());
        assertEquals(history, readCompleted(write(history)));
        for (int seat = 0; seat < 2; seat++) {
            var filtered = readCompleted(writeForPlayer(history, seat));
            assertEquals(history.forPlayer(seat), filtered);
            var replay = HandReplayer.replay(filtered);
            assertEquals(revealMask == 3, replay.outcomeVerified());
            assertEquals(SeatChips.of(10_000, 10_000), replay.lastSnapshot().stacks());
        }
    }

    @Test
    @DisplayName("J-07: filtering cannot hide a corrupt private deal")
    void validateBeforeFiltering() {
        HandHistory fold = read(fixture("valid/fold.json"));
        var events = new ArrayList<>(fold.events());
        events.set(3, new HandEvent.DealHole(1, ((HandEvent.DealHole) events.get(2)).cards()));
        var corrupt = new HandHistory(fold.header(), events);
        assertEquals(fold.forPlayer(0), corrupt.forPlayer(0));
        var error = assertThrows(HistoryFormatException.class, () -> writeForPlayer(corrupt, 0));
        assertEquals(INVALID_HISTORY, error.code());
        assertEquals(OptionalInt.of(4), error.eventNumber());
    }
}
