package io.pokerbaby.agents;

import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.HandState;
import io.pokerbaby.engine.LegalActions;
import io.pokerbaby.engine.PlayerView;
import io.pokerbaby.engine.SeatChips;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HeadsUpInputTest {
    private static final AgentDescriptor MODEL = descriptor("hu-features-v1", "pot-grid-v1");
    private static final ModelAdapter ADAPTER = new ModelAdapter(MODEL);
    private static final ModelAdapter P0 = new ModelAdapter(descriptor("visible-position-v1", "min-max-v1"));
    private static final HandMeta META = new HandMeta("test", List.of("A", "B"));

    private static AgentDescriptor descriptor(String obs, String actions) {
        return new AgentDescriptor("test", obs, actions, Optional.empty(), Optional.empty(), Optional.empty());
    }

    private static Deck deck(String cards) {
        return Deck.ordered(Arrays.stream(cards.split(" ")).map(Card::parse).toList());
    }

    private static ModelInput input(HandState state) {
        return ADAPTER.prepare(state.viewFor(state.actingSeat().orElseThrow()));
    }

    private static HandState play(HandState state, Action action) {
        return HandEngine.apply(state, state.actingSeat().orElseThrow(), action);
    }

    private static Action action(String token) {
        String[] parts = token.split(":");
        return switch (parts[0]) {
            case "FOLD" -> Action.fold();
            case "CHECK" -> Action.check();
            case "CALL" -> Action.call();
            case "BET" -> Action.betTo(Long.parseLong(parts[1]));
            case "RAISE" -> Action.raiseTo(Long.parseLong(parts[1]));
            default -> throw new AssertionError(token);
        };
    }

    @ParameterizedTest(name = "ПР-01, ПР-03, ХД-01–04: {0}")
    @CsvFileSource(resources = "/positions.tsv", numLinesToSkip = 1, delimiter = '\t')
    void referencePositions(String name, int button, long stack0, long stack1, long small, long big,
                            String cards, String moves, String x, String mask, String actions) {
        var state = HandEngine.start(new GameConfig(small, big), META, SeatChips.of(stack0, stack1), button, deck(cards));
        if (!moves.equals("-")) {
            for (String token : moves.split(",")) state = play(state, action(token));
        }
        var request = input(state);
        String[] columns = x.split(",");
        float[] expected = new float[128];
        assertEquals(expected.length, columns.length);
        for (int i = 0; i < columns.length; i++) expected[i] = Float.parseFloat(columns[i]);
        assertArrayEquals(expected, request.x(), name);
        request.x()[0] = Float.NaN;
        assertArrayEquals(expected, request.x(), "The cached tensor must be immutable");
        var tokens = actions.split(",");
        verifyGrid(state, ADAPTER, request, mask, tokens);
        var legacy = P0.prepare(state.viewFor(request.features().seat()));
        assertEquals(request.features(), legacy.features());
        assertThrows(IllegalStateException.class, legacy::x);
        // A fraction may already have reached the maximum, disabling P1 index 7.
        int last = mask.lastIndexOf('1');
        verifyGrid(state, P0, legacy, mask.substring(0, 4) + (last > 3 ? '1' : '0'),
                new String[]{tokens[0], tokens[1], tokens[2], tokens[3], last > 3 ? tokens[last] : "-"});
    }

    private static void verifyGrid(HandState state, ModelAdapter adapter, ModelInput request,
                                   String mask, String[] tokens) {
        assertEquals(mask.length(), tokens.length);
        assertEquals(mask.length(), request.actions().size());
        assertEquals(mask.length(), request.mask().size());
        for (int i = 0; i < mask.length(); i++) {
            var choice = new ModelOutput.Selected(request, adapter.descriptor(), i,
                    OptionalDouble.empty(), OptionalDouble.empty());
            boolean enabled = mask.charAt(i) == '1';
            assertEquals(enabled, request.mask().get(i));
            if (enabled) {
                var selected = adapter.resolve(request, choice, new ScriptedRandom());
                assertEquals(action(tokens[i]), selected.action());
                play(state, selected.action());
            } else {
                assertEquals("-", tokens[i]);
                assertTrue(request.actions().get(i).isEmpty());
                assertThrows(IllegalArgumentException.class, () -> adapter.resolve(request, choice, new ScriptedRandom()));
            }
        }
        assertThrows(IllegalArgumentException.class, () -> request.action(mask.length()));
        assertThrows(UnsupportedOperationException.class, () -> request.actions().clear());
        assertThrows(UnsupportedOperationException.class, () -> request.mask().clear());
    }

    @ParameterizedTest(name = "ПР-02: button {0}")
    @ValueSource(ints = {0, 1})
    void onlyVisibleCardsCanChangeTheTensor(int button) {
        for (boolean onButton : List.of(false, true)) {
            var first = flop(META, button, onButton, "2c As 3h Kd 4s Td Qh 8c 7d");
            var reversed = new HandMeta("different", List.of("B", "A"));
            var second = flop(reversed, button, onButton, onButton
                    ? "Ac As 3s Kd 4s Td Qh Js 8h" : "2c Kh 3h Qc 4s Td Qh Js 8h");
            assertArrayEquals(first.x(), second.x());
            assertEquals(first.mask(), second.mask());
            assertEquals(first.actions(), second.actions());
            var changed = flop(META, button, onButton, "2c As 3h Kd 4s Td Ah 8c 7d");
            float[] expected = first.x();
            expected[52 + 42] = 0;
            expected[52 + 50] = 1;
            assertArrayEquals(expected, changed.x());
        }
    }

    private static ModelInput flop(HandMeta meta, int button, boolean onButton, String cards) {
        var start = HandEngine.start(GameConfig.DEFAULT, meta, SeatChips.of(10000, 10000), button, deck(cards));
        var state = play(play(start, Action.call()), Action.check());
        return input(onButton ? play(state, Action.check()) : state);
    }

    @Test
    void countersAreCappedAndResetOnTheNextStreet() {
        var state = start(10000, 10000);
        for (int i = 2; i <= 20; i++) state = play(state, Action.raiseTo(i * 100L));
        assertEquals(1f, input(state).x()[127]);
        state = play(state, Action.call());
        assertArrayEquals(new float[3], Arrays.copyOfRange(input(state).x(), 125, 128));
    }

    @Test
    void nonStandardBlindsUseTheCurrentBigBlindAndThePotAfterCalling() {
        var state = HandEngine.start(new GameConfig(1, 3), META, SeatChips.of(19, 19), 1, Deck.shuffled(42));
        state = play(play(play(state, Action.call()), Action.check()), Action.betTo(4));
        var request = input(state);
        float[] x = request.x();
        assertEquals(1f / 3, x[109]);
        assertArrayEquals(new float[]{10f / 13, 4f / 7, 4f / 7, 8f / 11, 16f / 19},
                Arrays.copyOfRange(x, 118, 123));
        // The call makes a pot of 14. A third rounds to 5, a full pot reaches the stack cap.
        verifyGrid(state, ADAPTER, request, "10111110",
                new String[]{"FOLD", "-", "CALL", "RAISE:8", "RAISE:9", "RAISE:11", "RAISE:16", "-"});
    }

    @Test
    void clampDuplicateFractionsAndRoundHalfChipsUp() {
        var state = play(play(start(450, 450), Action.raiseTo(200)), Action.call());
        var foldedGrid = input(state);
        assertEquals(Action.betTo(133), foldedGrid.action(4));
        assertEquals(Action.betTo(200), foldedGrid.action(5));
        assertEquals(Action.betTo(250), foldedGrid.action(6));
        assertTrue(foldedGrid.actions().get(7).isEmpty());
        assertEquals(Action.betTo(250), P0.prepare(state.viewFor(1)).action(4));
        // Construct an odd pot directly: ordinary completed heads-up streets have equal contributions.
        var view = play(play(start(10000, 10000), Action.call()), Action.check()).viewFor(1);
        var odd = ADAPTER.prepare(with(view, SeatChips.of(200, 201), view.legalActions()));
        assertEquals(Action.betTo(134), odd.action(4));
        assertEquals(Action.betTo(201), odd.action(5));
        assertEquals(Action.betTo(401), odd.action(6));
    }

    private static PlayerView with(PlayerView view, SeatChips pot, LegalActions legal) {
        return new PlayerView(view.seat(), view.street(), view.board(), view.holeCards(), view.stacks(),
                view.streetBets(), pot, view.actingSeat(), view.lastRaiseIncrement(), legal, view.history(), view.result());
    }

    private static HandState start(long small, long big) {
        return HandEngine.start(GameConfig.DEFAULT, META, SeatChips.of(small, big), 0, Deck.shuffled(42));
    }

    @Test
    void allInCallsAndLargeStacksHaveFiniteFeatures() {
        var allIn = start(80, 100);
        assertEquals(30, input(allIn).features().legalActions().callAmount());
        assertTrue(play(allIn, input(allIn).action(2)).isComplete());
        long limit = SeatChips.MAX_INITIAL_STACK;
        var state = play(start(limit, limit), Action.raiseTo(400_000_000_000L));
        var request = input(state);
        for (float value : request.x()) assertTrue(value >= 0 && value <= 1);
        assertEquals(Action.raiseTo(limit), request.action(6));
        assertFalse(request.mask().get(7));
        play(state, request.action(6));
    }

    @Test
    void policyUsesOneDrawAtTheBoundaryAndForAForcedCheck() {
        var callOrFold = input(play(start(150, 10000), Action.raiseTo(150)));
        var value = OptionalDouble.of(-1.25);
        var equal = new ModelOutput.Policy(callOrFold, MODEL, List.of(1d, 0d, 1d, 0d, 0d, 0d, 0d, 0d), value);
        for (double u : new double[]{0.49, 0.50, Math.nextDown(1.0)}) {
            var random = new ScriptedRandom().roll(u);
            var choice = ADAPTER.resolve(callOrFold, equal, random);
            random.verifyConsumed();
            assertEquals(u < 0.5 ? 0 : 2, choice.index());
            assertEquals(-StrictMath.log(2), choice.logProb().orElseThrow());
            assertEquals(value, choice.value());
        }

        var view = play(start(10000, 10000), Action.call()).viewFor(1);
        var checkOnly = new LegalActions(false, true, 0, Optional.empty(), Optional.empty());
        var forced = ADAPTER.prepare(with(view, view.contributions(), checkOnly));
        var policy = new ModelOutput.Policy(forced, MODEL, List.of(0d, 1d, 0d, 0d, 0d, 0d, 0d, 0d), value);
        var random = new ScriptedRandom().roll(0.75);
        var choice = ADAPTER.resolve(forced, policy, random);
        random.verifyConsumed();
        assertEquals(Action.check(), choice.action());
        assertEquals(0.0, choice.logProb().orElseThrow());
    }

    @Test
    void malformedEightActionPoliciesNeverAdvanceThePlayerStream() {
        var input = input(start(10000, 10000));
        var random = new ScriptedRandom();
        for (var weights : List.of(List.of(1d), List.of(0d, 0d, 0d, 0d, 0d, 0d, 0d, 0d),
                List.of(1d, 0d, -1d, 0d, 0d, 0d, 0d, 0d), List.of(1d, 1d, 0d, 0d, 0d, 0d, 0d, 0d),
                List.of(Double.NaN, 0d, 1d, 0d, 0d, 0d, 0d, 0d),
                List.of(1d, 0d, Double.POSITIVE_INFINITY, 0d, 0d, 0d, 0d, 0d))) {
            var policy = new ModelOutput.Policy(input, MODEL, weights, OptionalDouble.of(0));
            assertThrows(IllegalArgumentException.class, () -> ADAPTER.resolve(input, policy, random));
        }
        var invalidValue = new ModelOutput.Policy(input, MODEL, List.of(1d, 0d, 1d, 0d, 0d, 0d, 0d, 0d),
                OptionalDouble.of(Double.NEGATIVE_INFINITY));
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.resolve(input, invalidValue, random));
    }

    @Test
    void rejectMissingDecisionsAndCrossedSchemasBeforeActing() {
        var view = start(10000, 10000).viewFor(0);
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.prepare(start(50, 100).viewFor(0)));
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.prepare(start(1000, 1000).viewFor(1)));
        assertThrows(IllegalArgumentException.class,
                () -> ADAPTER.prepare(with(view, view.contributions(), LegalActions.none())));
        for (var bad : List.of(descriptor("hu-features-v1", "min-max-v1"),
                descriptor("visible-position-v1", "pot-grid-v1"), descriptor("hu-features-v2", "pot-grid-v1"))) {
            assertThrows(IllegalArgumentException.class, () -> new ModelAdapter(bad));
            assertThrows(IllegalArgumentException.class, () -> new AgentFactory.Model(bad, () -> null));
        }
    }
}
