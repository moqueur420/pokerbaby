package io.pokerbaby.agents;

import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.HandState;
import io.pokerbaby.engine.SeatChips;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StandardAgentTest {
    private static final String CALLING = "calling-v1";
    private static final String RANDOM = "random-v1";
    private static final String TIGHT = "tight-v1";
    private static final String AGGRESSIVE = "aggressive-v1";
    private static final String HEURISTIC = "heuristic-v1";
    private static final String DEAL = "Ac 7c Kd 2d 3h 8s Qc 9s 4c";
    private final AgentRegistry registry = AgentRegistry.standard();

    StandardAgentTest() {
        registry.freeze();
    }

    private static HandState start(long small, long big, String deal) {
        Deck deck = Deck.ordered(Arrays.stream(deal.split(" ")).map(Card::parse).toList());
        return HandEngine.start(GameConfig.DEFAULT, new HandMeta("hand", List.of("A", "B")),
                SeatChips.of(small, big), 0, deck);
    }

    private static HandState start() {
        return start(10_000, 10_000, DEAL);
    }

    private static HandState flop(HandState start) {
        return HandEngine.apply(HandEngine.apply(start, 0, Action.call()), 1, Action.check());
    }

    private HandState verify(String id, HandState state, ScriptedRandom random, Action expected) {
        int seat = state.actingSeat().orElseThrow();
        PokerAgent agent = registry.require(id).create();
        Action action = agent.decide(state.viewFor(seat), random);
        assertEquals(expected, action, id);
        random.verifyConsumed();
        return HandEngine.apply(state, seat, action);
    }

    @Test
    void standardRegistryAcceptsExtensionsButProtectsItsIds() {
        var open = AgentRegistry.standard();
        var extension = new AgentFactory.Direct(AgentDescriptor.standard("other-v1"),
                registry.require(CALLING)::create);
        open.register(extension);
        assertThrows(IllegalArgumentException.class, () -> open.register(registry.require(RANDOM)));
        open.freeze();
        assertEquals(extension, open.require("other-v1"));
        assertThrows(IllegalArgumentException.class, () -> registry.require("other-v1"));
    }

    @ParameterizedTest(name = "Аг-01: {0} repeats a decision after intervening play")
    @ValueSource(strings = {CALLING, RANDOM, TIGHT, AGGRESSIVE, HEURISTIC})
    void sameViewAndRandomStateGiveTheSameActionAndNextDraw(String id) {
        assertEquals(AgentDescriptor.standard(id), registry.require(id).descriptor());
        var players = registry.createPlayers(id, id);
        assertNotSame(players.a(), players.b());
        var state = start();
        var view = state.viewFor(0);
        var first = new Random(42);
        Action expected = players.a().decide(view, first);
        var after = HandEngine.apply(state, 0, expected);
        long nextDraw = first.nextLong();
        var other = flop(state);
        HandEngine.apply(other, 1, players.a().decide(other.viewFor(1), first));
        var repeat = new Random(42);
        assertEquals(after, AgentTurn.play(state, 0, players.a(), repeat));
        assertEquals(nextDraw, repeat.nextLong());
        var independent = new Random(42);
        assertEquals(expected, players.b().decide(view, independent));
        assertEquals(nextDraw, independent.nextLong());
        assertThrows(IllegalArgumentException.class, () -> players.a().decide(state.viewFor(1), new ScriptedRandom()));
    }

    @Test
    void ag03RandomButtonUsesFoldCallRaiseOrderAndStreetTotal() {
        var state = start();
        verify(RANDOM, state, new ScriptedRandom().index(3, 0), Action.fold());
        verify(RANDOM, state, new ScriptedRandom().index(3, 1), Action.call());
        var after = verify(RANDOM, state, new ScriptedRandom().index(3, 2).amount(200, 10_001, 250),
                Action.raiseTo(250));
        assertEquals(200, state.stacks().get(0) - after.stacks().get(0));
        assertEquals(250, after.streetBets().get(0));
    }

    @Test
    void randomUsesCheckRaiseAfterLimpAndCheckBetAfterFlop() {
        var option = HandEngine.apply(start(), 0, Action.call());
        var flop = verify(RANDOM, option, new ScriptedRandom().index(2, 0), Action.check());
        verify(RANDOM, option, new ScriptedRandom().index(2, 1).amount(200, 10_001, 10_000),
                Action.raiseTo(10_000));
        verify(RANDOM, flop, new ScriptedRandom().index(2, 0), Action.check());
        verify(RANDOM, flop, new ScriptedRandom().index(2, 1).amount(100, 9_901, 100), Action.betTo(100));
        verify(RANDOM, flop, new ScriptedRandom().index(2, 1).amount(100, 9_901, 9_900), Action.betTo(9_900));
    }

    @Test
    void shortAllInsHaveNoAmountDraw() {
        verify(RANDOM, start(150, 10_000, DEAL), new ScriptedRandom().index(3, 2), Action.raiseTo(150));
        verify(RANDOM, flop(start(10_000, 160, DEAL)), new ScriptedRandom().index(2, 1), Action.betTo(60));
    }

    @Test
    void callWithTheRemainingStackDoesNotAllowAnotherRaise() {
        var state = start(80, 100, DEAL);
        assertEquals(30, state.viewFor(0).legalActions().callAmount());
        assertTrue(verify(CALLING, state, new ScriptedRandom(), Action.call()).isComplete());
        verify(AGGRESSIVE, state, new ScriptedRandom(), Action.call());
        verify(RANDOM, state, new ScriptedRandom().index(2, 1), Action.call());
        verify(HEURISTIC, state, new ScriptedRandom().roll(0.99), Action.call());
    }

    @Test
    void ag04AggressiveCutsOffAtSeventyWithoutChangingTheOriginalPosition() {
        var state = HandEngine.apply(start(), 0, Action.call());
        var before = state.viewFor(1);
        verify(AGGRESSIVE, state, new ScriptedRandom().index(100, 69), Action.raiseTo(200));
        verify(AGGRESSIVE, state, new ScriptedRandom().index(100, 70), Action.check());
        assertEquals(before, state.viewFor(1));
    }

    @Test
    void aggressiveUsesTheMinimumBetOrRaiseAndOtherwiseChecksOrCalls() {
        verify(AGGRESSIVE, flop(start()), new ScriptedRandom().index(100, 0), Action.betTo(100));
        verify(AGGRESSIVE, flop(start()), new ScriptedRandom().index(100, 99), Action.check());
        verify(AGGRESSIVE, start(160, 10_000, DEAL), new ScriptedRandom().index(100, 1), Action.raiseTo(160));
        verify(AGGRESSIVE, start(), new ScriptedRandom().index(100, 99), Action.call());
    }

    @ParameterizedTest(name = "Аг-05: button {0} {1}")
    @CsvSource({"7c,2d,false", "7c,7d,true", "2c,2d,true", "Tc,Jd,true", "Ad,Ts,true", "9c,Ad,false", "Td,9d,false"})
    void tightAndCallingPreflop(String first, String second, boolean call) {
        var state = start(10_000, 10_000, "Ac " + first + " Kd " + second + " 3h 8s Qc 9s 4c");
        verify(TIGHT, state, new ScriptedRandom(), call ? Action.call() : Action.fold());
        verify(CALLING, state, new ScriptedRandom(), Action.call());
    }

    @Test
    void ag02FreeCheckEvenWithWeakCards() {
        var state = HandEngine.apply(start(10_000, 10_000, "7c Ac 2d Kd 3h 8s Qc 9s 4c"), 0, Action.call());
        var flop = verify(TIGHT, state, new ScriptedRandom(), Action.check());
        verify(TIGHT, flop, new ScriptedRandom(), Action.check());
        verify(CALLING, flop, new ScriptedRandom(), Action.check());
    }

    @ParameterizedTest(name = "Аг-02: flop {0}")
    @CsvSource({"3h 8s Qc,false", "3h 3s Qc,true", "7h 8s Qc,true", "3h 7s 7d,true"})
    void tightUsesBothOwnCardsAndVisibleBoard(String board, boolean call) {
        var state = flop(start(10_000, 10_000, "Ac 7c Kd 2d " + board + " 9s 4c"));
        var facingBet = HandEngine.apply(state, 1, Action.betTo(100));
        verify(TIGHT, facingBet, new ScriptedRandom(), call ? Action.call() : Action.fold());
    }

    @Test
    void tightReevaluatesTheTurnAndRiverIncludingStraights() {
        var state = flop(start(10_000, 10_000, "Ac 7c Kd 2d 3h 4s Qc 5s 6c"));
        var turn = HandEngine.apply(HandEngine.apply(state, 1, Action.check()), 0, Action.check());
        verify(TIGHT, HandEngine.apply(turn, 1, Action.betTo(100)), new ScriptedRandom(), Action.fold());
        var river = HandEngine.apply(HandEngine.apply(turn, 1, Action.check()), 0, Action.check());
        verify(TIGHT, HandEngine.apply(river, 1, Action.betTo(100)), new ScriptedRandom(), Action.call());
    }

    @Test
    void ag06HeuristicUsesStrictFoldAndRaiseThresholds() {
        var state = HandEngine.apply(start(), 0, Action.raiseTo(500));
        assertEquals(400, state.viewFor(1).legalActions().callAmount());
        verify(HEURISTIC, state, new ScriptedRandom().roll(0.17), Action.fold());
        verify(HEURISTIC, state, new ScriptedRandom().roll(0.18), Action.call());
        verify(HEURISTIC, state, new ScriptedRandom().roll(0.88), Action.call());
        verify(HEURISTIC, state, new ScriptedRandom().roll(0.89), Action.raiseTo(900));
        var exactlyThreeBlinds = HandEngine.apply(start(), 0, Action.raiseTo(400));
        verify(HEURISTIC, exactlyThreeBlinds, new ScriptedRandom().roll(0.17), Action.call());
    }

    @Test
    void largeStacksAndCustomBlindsKeepLongBoundsAndScaleTheFoldThreshold() {
        long max = SeatChips.MAX_INITIAL_STACK;
        var state = HandEngine.start(new GameConfig(200, 400), new HandMeta("large", List.of("A", "B")),
                SeatChips.of(max, max), 0, Deck.shuffled(42));
        verify(RANDOM, state, new ScriptedRandom().index(3, 2).amount(800, max + 1, max), Action.raiseTo(max));
        var atLimit = HandEngine.apply(state, 0, Action.raiseTo(1_600));
        var aboveLimit = HandEngine.apply(state, 0, Action.raiseTo(1_601));
        verify(HEURISTIC, atLimit, new ScriptedRandom().roll(0.1), Action.call());
        verify(HEURISTIC, aboveLimit, new ScriptedRandom().roll(0.1), Action.fold());
    }

    @Test
    void heuristicBetsHalfPotAboveThresholdAndCapsAtRemainingStack() {
        var raised = HandEngine.apply(start(), 0, Action.raiseTo(350));
        var flop = HandEngine.apply(raised, 1, Action.call());
        verify(HEURISTIC, flop, new ScriptedRandom().roll(0.58), Action.check());
        verify(HEURISTIC, flop, new ScriptedRandom().roll(0.59), Action.betTo(350));
        verify(HEURISTIC, flop(start(10_000, 160, DEAL)), new ScriptedRandom().roll(0.99), Action.betTo(60));
    }
}
