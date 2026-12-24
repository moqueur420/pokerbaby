package io.pokerbaby.agents;

import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandEvent;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.HandState;
import io.pokerbaby.engine.IllegalActionException;
import io.pokerbaby.engine.SeatChips;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentTurnTest {
    private static final HandState START = HandEngine.start(GameConfig.DEFAULT,
            new HandMeta("hand", List.of("A", "B")), SeatChips.of(10_000, 10_000), 0, Deck.shuffled(42));

    @Test
    void ag01PassesOnlyTheActingViewAndAssignedStreamOnce() {
        var calls = new AtomicInteger();
        var stream = new Random(7);
        var next = AgentTurn.play(START, 0, (view, random) -> {
            calls.incrementAndGet();
            assertEquals(START.viewFor(0), view);
            assertSame(stream, random);
            return Action.call();
        }, stream);
        assertEquals(1, calls.get());
        assertEquals(HandEngine.apply(START, 0, Action.call()), next);
    }

    @Test
    void ag01NoDecisionAfterSettlementOrForAnotherSeat() {
        PokerAgent unexpected = (view, random) -> {
            throw new AssertionError("Unexpected decision");
        };
        var random = new ScriptedRandom();
        var folded = HandEngine.apply(START, 0, Action.fold());
        assertSame(folded, AgentTurn.play(folded, 0, unexpected, random));
        assertThrows(IllegalArgumentException.class, () -> AgentTurn.play(START, 1, unexpected, random));
    }

    @ParameterizedTest(name = "Аг-07: player A at seat {0}, both blinds all-in")
    @ValueSource(ints = {0, 1})
    void blindsSettleOnceWithoutAnyAgentDecision(int seatA) {
        // Dealing order for examples/p0/valid/automatic.json, starting off the button.
        var cards = List.of("4d", "2s", "Th", "Jh", "8h", "3c", "Td", "6c", "Ts")
                .stream().map(Card::parse).toList();
        var ids = seatA == 0 ? List.of("A", "B") : List.of("B", "A");
        var state = HandEngine.start(GameConfig.DEFAULT, new HandMeta("auto", ids),
                SeatChips.of(50, 100), 0, Deck.ordered(cards));

        assertTrue(state.isComplete());
        assertTrue(state.actingSeat().isEmpty());
        var result = state.result().orElseThrow();
        assertTrue(result.wasShowdown());
        assertEquals(cards.subList(4, 9), state.board());
        assertEquals(SeatChips.of(0, 50), result.returnedChips());
        assertEquals(SeatChips.of(50, 50), result.contributions());
        assertEquals(SeatChips.of(0, 100), result.payouts());
        assertEquals(SeatChips.of(0, 150), state.stacks());
        assertEquals(0, state.pot());

        PokerAgent a = (view, random) -> { throw new AssertionError("Unexpected decision for A"); };
        PokerAgent b = (view, random) -> { throw new AssertionError("Unexpected decision for B"); };
        assertSame(state, AgentTurn.play(state, seatA, a, new ScriptedRandom()));
        assertSame(state, AgentTurn.play(state, 1 - seatA, b, new ScriptedRandom()));
        var events = state.history().events();
        assertTrue(events.stream().noneMatch(HandEvent.ActionTaken.class::isInstance));
        assertEquals(List.of(new HandEvent.ReturnUncalled(1, 50), new HandEvent.Payout(1, 100)),
                events.stream().filter(e -> e instanceof HandEvent.ReturnUncalled || e instanceof HandEvent.Payout)
                        .toList());
    }

    @Test
    void invalidOrFailedDecisionsStopWithoutSubstitution() {
        var random = new ScriptedRandom();
        assertThrows(IllegalStateException.class, () -> AgentTurn.play(START, 0, (v, r) -> null, random));
        var error = assertThrows(IllegalActionException.class, () ->
                AgentTurn.play(START, 0, (v, r) -> Action.raiseTo(199), random));
        assertEquals(IllegalActionException.Code.BELOW_MINIMUM, error.code());
        var failure = new IllegalArgumentException("failed decision");
        assertSame(failure, assertThrows(IllegalArgumentException.class, () ->
                AgentTurn.play(START, 0, (v, r) -> { throw failure; }, random)));
    }

    @ParameterizedTest(name = "Аг-01: reference pair {0}, leg {1}")
    @CsvFileSource(resources = "/pairs.csv", numLinesToSkip = 1)
    void randomAndCallingMatchReferenceDecisions(int unit, int leg, long deckSeed, long seedA, long seedB,
                                                long stack0, long stack1, long netA, int decisions,
                                                boolean showdown, int winnerSeat, String actions) {
        var registry = AgentRegistry.standard();
        registry.freeze();
        var players = registry.createPlayers("random-v1", "calling-v1");
        var randomA = new Random(seedA);
        var randomB = new Random(seedB);
        var ids = leg == 0 ? List.of("A", "B") : List.of("B", "A");
        var meta = new HandMeta("paired-" + unit + "-" + leg + "-0", ids);
        var state = HandEngine.start(GameConfig.DEFAULT, meta, SeatChips.of(10_000, 10_000), 0, Deck.shuffled(deckSeed));

        // A sits at seat 0 on the first leg and seat 1 on the return leg.
        for (int i = 0; i < decisions; i++) {
            int seat = state.actingSeat().orElseThrow();
            state = seat == leg ? AgentTurn.play(state, seat, players.a(), randomA)
                    : AgentTurn.play(state, seat, players.b(), randomB);
        }

        assertTrue(state.isComplete());
        String actual = state.history().events().stream()
                .filter(HandEvent.ActionTaken.class::isInstance)
                .map(HandEvent.ActionTaken.class::cast)
                .map(HandEvent.ActionTaken::action)
                .map(a -> a.type().name() + (a.to().isPresent() ? "-" + a.to().getAsLong() : ""))
                .collect(Collectors.joining(" "));
        assertEquals(actions, actual);
        assertEquals(SeatChips.of(stack0, stack1), state.stacks());
        assertEquals(netA, state.stacks().get(leg) - 10_000);
        var result = state.result().orElseThrow();
        assertEquals(showdown, !result.ranks().isEmpty());
        assertEquals(winnerSeat, result.winnerSeat().orElse(-1));
    }
}
