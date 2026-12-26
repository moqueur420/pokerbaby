package io.pokerbaby.engine;

import io.pokerbaby.engine.json.HandHistoryJson;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** P0 section 18.1, compiled against the frozen test source from core. */
class MillionHandsTest {
    private static final int COUNT = 1_000_000;

    @Test
    @Tag("slow")
    void millionHands() throws NoSuchAlgorithmException {
        var series = MessageDigest.getInstance("SHA-256");
        long zero = 0;
        long decisions = 0;
        long snapshots = 0;
        assertEquals(20261114L, SeededHands.SEED);
        for (int index = 0; index < COUNT; index++) {
            try {
                var played = SeededHands.play(index);
                verify(played, series);
                if (played.actions().isEmpty()) zero++;
                decisions += played.actions().size();
                snapshots += played.end().history().events().size() + 1;
            } catch (RuntimeException | AssertionError error) {
                throw new AssertionError("index=" + index + ", seed=" + (SeededHands.SEED + index)
                        + ", first mismatch: " + error.getMessage(), error);
            }
            if ((index + 1) % 100_000 == 0) System.out.println("Verified " + (index + 1) + " hands");
        }
        assertTrue(zero > 0 && zero < COUNT);
        System.out.println("MillionHandsTest: hands=" + COUNT + ", seed=" + SeededHands.SEED
                + ", decisions=" + decisions + ", zeroDecisionHands=" + zero + ", snapshots=" + snapshots
                + ", ndjsonSha256=" + HexFormat.of().formatHex(series.digest()));
    }

    private static void verify(SeededHands.PlayedHand played, MessageDigest series) {
        HandState end = played.end();
        assertTrue(end.isComplete(), "expected completed hand");
        long supply = end.history().header().startingStacks().total();
        for (var state : played.states()) {
            balances(supply, state.stacks(), state.streetBets(), state.contributions());
            for (int seat = 0; seat < 2; seat++) {
                var visible = state.viewFor(seat);
                assertEquals(state.holeCards().get(seat), visible.holeCards(), "own hole cards");
                assertEquals(state.board(), visible.board(), "public board");
                boolean reveal = state.isComplete() && state.result().orElseThrow().wasShowdown();
                assertEquals(reveal, visible.opponentCards().isPresent(), "opponent visibility");
                if (reveal) assertEquals(state.holeCards().get(1 - seat), visible.opponentCards().orElseThrow());
                hidden(visible.history(), seat, reveal);
            }
        }
        assertEquals(0, end.pot(), "final pot");
        assertEquals(0, end.streetBets().total(), "final street bets");
        assertEquals(supply, end.stacks().total(), "settled supply");
        byte[] bytes = HandHistoryJson.write(end.history());
        var restored = HandHistoryJson.readCompleted(bytes);
        assertEquals(end.history(), restored, "JSON round trip");
        assertArrayEquals(bytes, HandHistoryJson.write(restored), "canonical JSON");
        assertArrayEquals(bytes, HandHistoryJson.write(SeededHands.play(played.index()).end().history()),
                "second play with identical inputs");
        series.update(bytes);
        series.update((byte) '\n');

        var replay = HandReplayer.replay(restored);
        assertTrue(replay.outcomeVerified(), "independently verified result");
        assertEquals(restored.events().size() + 1, replay.steps().size(), "N+1 snapshots");
        assertEquals(played.actions().size(), replay.decisions().size(), "decision count");
        boolean[] revealed = new boolean[2];
        int decision = 0;
        for (int i = 0; i < replay.steps().size(); i++) {
            ReplayStep step = replay.steps().get(i);
            assertEquals(i, step.eventNumber(), "event number");
            assertEquals(i == 0 ? null : restored.events().get(i - 1), step.event().orElse(null), "replay event");
            if (step.event().orElse(null) instanceof HandEvent.Showdown show) revealed[show.seat()] = true;
            HandSnapshot snapshot = step.snapshot();
            balances(supply, snapshot.stacks(), snapshot.streetBets(), snapshot.contributions());
            for (int seat = 0; seat < 2; seat++) {
                var view = snapshot.forPlayer(seat);
                int opponent = 1 - seat;
                assertEquals(snapshot.holeCards().get(seat), view.holeCards().get(seat), "own cards in replay");
                assertEquals(revealed[opponent] ? snapshot.holeCards().get(opponent) : List.of(),
                        view.holeCards().get(opponent), "opponent cards in replay");
                if (!revealed[opponent]) assertTrue(view.ranks().get(opponent).isEmpty(), "opponent rank");
                hidden(view.history(), seat, revealed[opponent]);
            }
            if (snapshot.decisionPoint()) {
                var original = played.states().get(decision);
                var actual = replay.decisions().get(decision);
                assertEquals(played.actions().get(decision), actual.action(), "action and seat");
                assertEquals(snapshot, actual.snapshot(), "snapshot before action");
                assertEquals(original.history(), snapshot.history(), "decision history");
                assertEquals(original.street(), snapshot.street(), "street");
                assertEquals(original.board(), snapshot.board(), "board");
                assertEquals(original.holeCards(), snapshot.holeCards(), "dealt cards");
                assertEquals(original.stacks(), snapshot.stacks(), "stacks");
                assertEquals(original.streetBets(), snapshot.streetBets(), "street bets");
                assertEquals(original.contributions(), snapshot.contributions(), "committed chips");
                assertEquals(original.actingSeat(), snapshot.actingSeat(), "actor");
                assertEquals(original.actedSeats(), snapshot.actedSeats(), "acted seats");
                assertEquals(original.lastRaiseIncrement(), snapshot.lastRaiseIncrement(), "raise increment");
                assertEquals(HandEngine.legalActions(original), snapshot.legalActions(), "legal options");
                decision++;
            }
        }
        assertEquals(played.actions().size(), decision, "visited decisions");
        var last = replay.lastSnapshot();
        assertTrue(last.isComplete(), "completed replay");
        assertEquals(end.result().orElseThrow().payouts(), last.payouts(), "payouts");
        assertEquals(end.stacks(), last.stacks(), "settled stacks");
        assertEquals(end.board(), last.board(), "final board");
        assertEquals(0, last.pot(), "final replay pot");
        assertEquals(0, last.streetBets().total(), "final replay street bets");
    }

    private static void balances(long supply, SeatChips stacks, SeatChips bets, SeatChips contributions) {
        assertEquals(supply, Math.addExact(stacks.total(), contributions.total()), "chip conservation");
        for (int seat = 0; seat < 2; seat++) {
            assertTrue(stacks.get(seat) >= 0, "negative stack");
            assertTrue(bets.get(seat) >= 0 && bets.get(seat) <= contributions.get(seat), "invalid bet");
            assertTrue(contributions.get(seat) >= 0, "negative contribution");
        }
    }

    private static void hidden(HandHistory history, int seat, boolean revealed) {
        for (var event : history.events()) {
            if (event instanceof HandEvent.DealHole hole) assertEquals(seat, hole.seat(), "private deal");
            if (event instanceof HandEvent.Showdown shown && shown.seat() != seat) {
                assertTrue(revealed, "premature reveal");
            }
        }
    }
}
