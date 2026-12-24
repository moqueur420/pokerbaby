package io.pokerbaby.agents;

import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandCategory;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandEvent;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.HandState;
import io.pokerbaby.engine.LegalActions;
import io.pokerbaby.engine.PlayerView;
import io.pokerbaby.engine.SeatChips;
import io.pokerbaby.engine.Street;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelAdapterTest {
    private static final String OBS = ModelAdapter.OBSERVATION_VERSION;
    private static final String ACT = ModelAdapter.ACTION_VERSION;
    private static final Optional<String> WEIGHTS = Optional.of("ab".repeat(32));
    private static final Optional<String> VERSION = Optional.of("weights-v1");
    private static final OptionalDouble NONE = OptionalDouble.empty();
    private static final AgentDescriptor MODEL = new AgentDescriptor("sample-v1", OBS, ACT,
            VERSION, WEIGHTS, Optional.empty());
    private static final ModelAdapter ADAPTER = new ModelAdapter(MODEL);
    private static final HandState START = start(10_000, 10_000);
    private static final HandState FLOP = flop(START);

    private static HandState start(long small, long big) {
        return HandEngine.start(GameConfig.DEFAULT, new HandMeta("hand", List.of("A", "B")),
                SeatChips.of(small, big), 0, Deck.shuffled(42));
    }

    private static HandState flop(HandState start) {
        return HandEngine.apply(HandEngine.apply(start, 0, Action.call()), 1, Action.check());
    }

    private static ModelInput input(HandState state) {
        return ADAPTER.prepare(state.viewFor(state.actingSeat().orElseThrow()));
    }

    private static ModelAdapter.Decision select(ModelInput input, int index) {
        return ADAPTER.resolve(input, new ModelOutput.Selected(input, MODEL, index, NONE, NONE), new ScriptedRandom());
    }

    @Test
    void ag12ButtonUsesFoldCallAndTwoInclusiveRaiseTotals() {
        var input = input(START);
        assertEquals(List.of(true, false, true, true, true), input.mask());
        assertEquals(List.of(Optional.of(Action.fold()), Optional.empty(), Optional.of(Action.call()),
                Optional.of(Action.raiseTo(200)), Optional.of(Action.raiseTo(10_000))), input.actions());
        for (int index : List.of(0, 2, 3, 4)) {
            var decision = select(input, index);
            assertSame(input, decision.input());
            assertEquals(index, decision.index());
            assertTrue(decision.logProb().isEmpty());
            assertTrue(decision.value().isEmpty());
            HandEngine.apply(START, 0, decision.action());
        }
        var raised = HandEngine.apply(START, 0, select(input, 3).action());
        assertEquals(150, START.stacks().get(0) - raised.stacks().get(0));
    }

    @Test
    void ag12CheckMayAccompanyEitherRaiseOrBet() {
        var option = input(HandEngine.apply(START, 0, Action.call()));
        var flop = input(FLOP);
        assertEquals(List.of(false, true, false, true, true), option.mask());
        assertEquals(option.mask(), flop.mask());
        assertEquals(Action.check(), select(option, 1).action());
        assertEquals(Action.raiseTo(200), select(option, 3).action());
        assertEquals(Action.betTo(100), select(flop, 3).action());
        assertEquals(Action.betTo(9_900), select(flop, 4).action());
        HandEngine.apply(FLOP, 1, select(flop, 4).action());
    }

    @Test
    void ag12ShortAllInKeepsOnlyTheFirstEquivalentIndex() {
        var shortRaise = input(start(150, 10_000));
        assertEquals(List.of(true, false, true, true, false), shortRaise.mask());
        assertEquals(Action.raiseTo(150), select(shortRaise, 3).action());
        assertThrows(IllegalArgumentException.class, () -> select(shortRaise, 4));
        var shortBet = input(flop(start(10_000, 160)));
        assertEquals(List.of(false, true, false, true, false), shortBet.mask());
        assertEquals(Action.betTo(60), select(shortBet, 3).action());
        assertThrows(IllegalArgumentException.class, () -> select(shortBet, 4));
        var allInCall = input(start(80, 100));
        assertEquals(List.of(true, false, true, false, false), allInCall.mask());
        assertEquals(Action.call(), select(allInCall, 2).action());
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 1, 5})
    void ag12RejectsIllegalIndexBeforeApplyingTheAction(int index) {
        var agent = ADAPTER.asAgent(in -> new ModelOutput.Selected(in, MODEL, index, NONE, NONE));
        assertThrows(IllegalArgumentException.class, () -> AgentTurn.play(START, 0, agent, new ScriptedRandom()));
    }

    private static PlayerView with(PlayerView view, LegalActions legal, HandEvent event) {
        return new PlayerView(view.seat(), view.street(), view.board(), view.holeCards(), view.stacks(),
                view.streetBets(), view.contributions(), view.actingSeat(), view.lastRaiseIncrement(), legal,
                event == null ? view.history() : view.history().append(event), view.result());
    }

    @Test
    void ag11RejectsInconsistentPreDecisionHistory() {
        var view = START.viewFor(0);
        var other = START.holeCards().get(1);
        for (var event : List.of(new HandEvent.Showdown(1, other, HandCategory.ONE_PAIR),
                new HandEvent.ReturnUncalled(1, 50), new HandEvent.Payout(1, 100), new HandEvent.DealHole(0, other),
                new HandEvent.DealBoard(Street.FLOP, FLOP.board()))) {
            var malformed = with(view, view.legalActions(), event);
            assertThrows(IllegalArgumentException.class, () -> ADAPTER.prepare(malformed));
        }
        var features = input(START).features();
        assertThrows(IllegalArgumentException.class, () -> new ModelInput.Features(
                features.seat(), features.buttonSeat(), features.config(), features.startingStacks(),
                features.street(), features.holeCards(), features.board(), features.stacks(),
                features.streetBets(), features.contributions(), features.lastRaiseIncrement(),
                START.history().events(), features.legalActions()));
    }

    @Test
    void ag12RejectsAbsentDecisionAndEmptyMask() {
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.prepare(START.viewFor(1)));
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.prepare(start(50, 100).viewFor(0)));
        var empty = with(START.viewFor(0), LegalActions.none(), null);
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.prepare(empty));
    }

    @Test
    void inputAndPolicyAreImmutableSnapshots() {
        var input = input(FLOP);
        assertThrows(UnsupportedOperationException.class, () -> input.features().history().clear());
        assertThrows(UnsupportedOperationException.class, () -> input.features().board().clear());
        assertThrows(UnsupportedOperationException.class, () -> input.features().holeCards().clear());
        assertThrows(UnsupportedOperationException.class, () -> input.actions().clear());
        assertThrows(UnsupportedOperationException.class, () -> input.mask().clear());
        var weights = new ArrayList<>(List.of(0.0, 1.0, 0.0, 2.0, 0.0));
        var policy = new ModelOutput.Policy(input, MODEL, weights, NONE);
        weights.clear();
        assertEquals(5, policy.weights().size());
        assertThrows(UnsupportedOperationException.class, () -> policy.weights().clear());
    }

    private static Stream<HandState> positions() {
        return Stream.of(START, FLOP, start(150, 10_000), flop(start(10_000, 160)));
    }

    @ParameterizedTest(name = "Аг-13: immediate and deferred position {index}")
    @MethodSource("positions")
    void delayedEvaluationMatchesSynchronousPlayAndConsumesOnlyOneDraw(HandState state) {
        var evaluator = SinglePositionEvaluator.uniform(MODEL);
        var immediate = new Random(42);
        var deferred = new Random(42);
        int seat = state.actingSeat().orElseThrow();
        var expected = AgentTurn.play(state, seat, ADAPTER.asAgent(evaluator), immediate);

        var request = input(state);
        var other = input(FLOP);
        var reply = evaluator.evaluate(request);
        ADAPTER.resolve(other, evaluator.evaluate(other), new Random(17));
        assertEquals(reply, evaluator.evaluate(request));
        var decision = ADAPTER.resolve(request, reply, deferred);
        assertEquals(expected, HandEngine.apply(state, seat, decision.action()));
        var control = new Random(42);
        control.nextDouble();
        long next = control.nextLong();
        assertEquals(next, immediate.nextLong());
        assertEquals(next, deferred.nextLong());
    }

    @Test
    void ag13RejectsAnotherRequestEvenForAnIdenticalPosition() {
        var input = input(START);
        var other = input(START);
        var response = SinglePositionEvaluator.uniform(MODEL).evaluate(other);
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.resolve(input, response, new ScriptedRandom()));
    }

    private static Stream<AgentDescriptor> incompatibleVersions() {
        return Stream.of(
                new AgentDescriptor("sample-v2", OBS, ACT, VERSION, WEIGHTS, Optional.empty()),
                new AgentDescriptor("sample-v1", "obs-v2", ACT, VERSION, WEIGHTS, Optional.empty()),
                new AgentDescriptor("sample-v1", OBS, "act-v2", VERSION, WEIGHTS, Optional.empty()),
                new AgentDescriptor("sample-v1", OBS, ACT, Optional.of("weights-v2"), WEIGHTS, Optional.empty()),
                new AgentDescriptor("sample-v1", OBS, ACT, VERSION, Optional.of("cd".repeat(32)), Optional.empty()),
                new AgentDescriptor("sample-v1", OBS, ACT, VERSION, WEIGHTS, Optional.of("ef".repeat(32))));
    }

    @ParameterizedTest(name = "Аг-13: incompatible descriptor {index}")
    @MethodSource("incompatibleVersions")
    void rejectIncompatibleVersionsBeforeRandomDraw(AgentDescriptor incompatible) {
        var input = input(START);
        var reply = SinglePositionEvaluator.uniform(incompatible).evaluate(input);
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.resolve(input, reply, new ScriptedRandom()));
    }

    @Test
    void ag13AdapterMustMatchTheOriginalInput() {
        var input = input(START);
        var other = new AgentDescriptor("other-v1", OBS, ACT, VERSION, WEIGHTS, Optional.empty());
        var adapter = new ModelAdapter(other);
        var response = SinglePositionEvaluator.uniform(other).evaluate(input);
        assertThrows(IllegalArgumentException.class, () -> adapter.resolve(input, response, new ScriptedRandom()));
    }

    @Test
    void supportsExplicitEstimatesWithoutDrawingOrInventingMissingValues() {
        var input = input(START);
        var reply = new ModelOutput.Selected(input, MODEL, 2, OptionalDouble.of(-1.5), OptionalDouble.of(-0.2));
        var decision = ADAPTER.resolve(input, reply, new ScriptedRandom());
        assertEquals(Action.call(), decision.action());
        assertEquals(-1.5, decision.logProb().orElseThrow());
        assertEquals(-0.2, decision.value().orElseThrow());
    }

    @Test
    void samplingSkipsZeroWeightsAndHandlesAnExactBoundary() {
        var input = input(START);
        var reply = new ModelOutput.Policy(input, MODEL, List.of(1.0, 0.0, 0.0, 3.0, 0.0), OptionalDouble.of(0.5));
        assertEquals(0, ADAPTER.resolve(input, reply, new ScriptedRandom().roll(0)).index());
        var random = new ScriptedRandom().roll(0.25);
        var decision = ADAPTER.resolve(input, reply, random);
        random.verifyConsumed();
        assertEquals(Action.raiseTo(200), decision.action());
        assertEquals(Math.log(0.75), decision.logProb().orElseThrow(), 1e-14);
        assertEquals(0.5, decision.value().orElseThrow());
    }

    @Test
    void policyIsIndependentOfTheScaleOfItsWeights() {
        var input = input(START);
        for (double scale : new double[]{Double.MIN_VALUE, 1, 1e300}) {
            var reply = new ModelOutput.Policy(input, MODEL, List.of(scale, 0.0, scale, 0.0, 0.0), NONE);
            assertEquals(0, ADAPTER.resolve(input, reply, new ScriptedRandom().roll(0.49)).index());
            assertEquals(2, ADAPTER.resolve(input, reply, new ScriptedRandom().roll(0.5)).index());
        }
    }

    @Test
    void invalidMetricsAndWeightsAreRejectedWithoutRandomDraws() {
        var input = input(START);
        var random = new ScriptedRandom();
        for (double invalid : new double[]{1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            var reply = new ModelOutput.Selected(input, MODEL, 2, OptionalDouble.of(invalid), NONE);
            assertThrows(IllegalArgumentException.class, () -> ADAPTER.resolve(input, reply, random));
        }
        for (var weights : List.of(List.of(1.0), List.of(0.0, 0.0, 0.0, 0.0, 0.0),
                List.of(1.0, 1.0, 1.0, 1.0, 1.0), List.of(1.0, 0.0, -1.0, 0.0, 0.0),
                List.of(1.0, 0.0, Double.NaN, 0.0, 0.0),
                List.of(Double.MAX_VALUE, 0.0, Double.MAX_VALUE, 0.0, 0.0))) {
            var reply = new ModelOutput.Policy(input, MODEL, weights, NONE);
            assertThrows(IllegalArgumentException.class, () -> ADAPTER.resolve(input, reply, random));
        }
        var policy = new ModelOutput.Policy(input, MODEL, List.of(1.0, 0.0, 1.0, 0.0, 0.0),
                OptionalDouble.of(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.resolve(input, policy, random));
    }
}
