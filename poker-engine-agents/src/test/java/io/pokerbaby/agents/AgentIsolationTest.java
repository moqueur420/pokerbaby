package io.pokerbaby.agents;

import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandEvent;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.HandState;
import io.pokerbaby.engine.PlayerView;
import io.pokerbaby.engine.SeatChips;
import io.pokerbaby.engine.Street;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P0.3 Аг-08 and Аг-11. Only information available before the decision may affect it. */
class AgentIsolationTest {
    private static final List<Card> OWN = cards("As", "Kh");
    private static final List<Card> OPPONENT = cards("Ad", "Ac");
    private static final List<Card> OTHER_HAND = cards("2c", "3d");
    private static final List<Card> BOARD = cards("7c", "5d", "Js", "Kc", "Qs");
    private static final List<Card> OTHER_BOARD = cards("Tc", "6d", "8h", "4h", "6s");

    private static List<Card> cards(String... names) {
        return Stream.of(names).map(Card::parse).toList();
    }

    private static Stream<Arguments> decisions() {
        var cases = Stream.<Arguments>builder();
        for (String id : List.of("calling-v1", "random-v1", "tight-v1", "aggressive-v1", "heuristic-v1")) {
            for (Street street : List.of(Street.PREFLOP, Street.FLOP, Street.TURN, Street.RIVER)) {
                cases.add(Arguments.of(id, street, 0));
                cases.add(Arguments.of(id, street, 1));
            }
        }
        return cases.build();
    }

    @ParameterizedTest(name = "Аг-08: {0}, {1}, seat {2}")
    @MethodSource("decisions")
    void hiddenCardsCannotChangeTheObservationActionOrRandomStream(String id, Street street, int seat) {
        var registry = AgentRegistry.standard();
        registry.freeze();
        var factory = registry.require(id);
        var original = position(street, seat, OPPONENT, BOARD);
        var expected = original.viewFor(seat);
        assertTrue(expected.isMyTurn());
        assertEquals(OWN, expected.holeCards());
        assertEquals(BOARD.subList(0, original.board().size()), expected.board());
        assertTrue(expected.opponentCards().isEmpty());
        assertTrue(expected.result().isEmpty());
        assertEquals(original.history().events().stream()
                        .filter(e -> !(e instanceof HandEvent.DealHole hole) || hole.seat() == seat).toList(),
                expected.history().events());

        var variants = variants(street, seat, original);
        for (long seed : List.of(7L, 42L, 4096L)) {
            var reference = play(original, expected, factory.create(), seed);
            for (var variant : variants) {
                assertEquals(reference, play(variant, expected, factory.create(), seed));
            }
        }
    }

    @ParameterizedTest(name = "Аг-11: model input on {0} for both seats")
    @EnumSource(value = Street.class, names = {"PREFLOP", "FLOP", "TURN", "RIVER"})
    void modelFeaturesExcludeHiddenCardsAndServiceMetadata(Street street) {
        var descriptor = new AgentDescriptor("test-v1", ModelAdapter.OBSERVATION_VERSION,
                ModelAdapter.ACTION_VERSION, Optional.empty(), Optional.empty(), Optional.empty());
        var adapter = new ModelAdapter(descriptor);
        for (int seat = 0; seat <= 1; seat++) {
            var original = position(street, seat, OPPONENT, BOARD);
            var view = original.viewFor(seat);
            var reference = adapter.prepare(view);
            var features = reference.features();
            assertEquals(OWN, features.holeCards());
            assertEquals(view.board(), features.board());
            assertEquals(view.history().events(), features.history());
            assertEquals(view.pot(), features.pot());
            assertEquals(view.legalActions(), features.legalActions());
            assertEquals(view.buttonSeat(), features.buttonSeat());
            assertEquals(view.config(), features.config());
            assertEquals(view.stacks(), features.stacks());
            assertEquals(view.streetBets(), features.streetBets());
            assertEquals(view.lastRaiseIncrement(), features.lastRaiseIncrement());
            assertEquals(view.history().header().startingStacks(), features.startingStacks());
            assertEquals(seat, features.seat());
            assertEquals(street, features.street());

            var variants = variants(street, seat, original);
            var renamed = position(street, seat, OPPONENT, BOARD,
                    new HandMeta("other", List.of("X", "Y"), Optional.of(Instant.EPOCH)));
            assertNotEquals(view.meta(), renamed.meta());
            variants.add(renamed);
            for (var variant : variants) {
                var input = adapter.prepare(variant.viewFor(seat));
                assertEquals(features, input.features());
                assertEquals(reference.mask(), input.mask());
                assertEquals(reference.actions(), input.actions());
            }
        }
    }

    private static List<HandState> variants(Street street, int seat, HandState original) {
        var variants = new ArrayList<HandState>();
        variants.add(position(street, seat, OTHER_HAND, BOARD));
        if (street != Street.RIVER) {
            // Keep the exposed prefix and replace every card yet to be dealt.
            int visible = original.board().size();
            var changed = new ArrayList<>(BOARD.subList(0, visible));
            changed.addAll(OTHER_BOARD.subList(visible, OTHER_BOARD.size()));
            variants.add(position(street, seat, OPPONENT, changed));
            variants.add(position(street, seat, OTHER_HAND, changed));
        }

        return variants;
    }

    private static HandState position(Street street, int seat, List<Card> opponent, List<Card> board) {
        return position(street, seat, opponent, board, new HandMeta("hand", List.of("A", "B")));
    }

    private static HandState position(Street street, int seat, List<Card> opponent, List<Card> board, HandMeta meta) {
        // With button 0 the engine deals to seat 1 first in each round.
        var first = seat == 1 ? OWN : opponent;
        var second = seat == 0 ? OWN : opponent;
        var order = new ArrayList<>(List.of(first.getFirst(), second.getFirst(), first.getLast(), second.getLast()));
        order.addAll(board);
        var state = HandEngine.start(GameConfig.DEFAULT, meta, SeatChips.of(10_000, 10_000), 0, Deck.ordered(order));

        if (street == Street.PREFLOP) {
            state = seat == 0 ? state : HandEngine.apply(state, 0, Action.raiseTo(500));
        } else {
            state = HandEngine.apply(HandEngine.apply(state, 0, Action.call()), 1, Action.check());
            while (state.street() != street) {
                state = HandEngine.apply(HandEngine.apply(state, 1, Action.check()), 0, Action.check());
            }
            if (seat == 0) state = HandEngine.apply(state, 1, Action.betTo(500));
        }
        assertEquals(street, state.street());
        assertEquals(seat, state.actingSeat().orElseThrow());
        assertEquals(opponent, state.holeCards().get(1 - seat));
        assertEquals(board.subList(state.board().size(), board.size()), state.deck().remainingCards());
        return state;
    }

    private record Decision(Action action, long nextDraw) {
    }

    private static Decision play(HandState state, PlayerView expected, PokerAgent agent, long seed) {
        var stream = new Random(seed);
        var next = AgentTurn.play(state, expected.seat(), (view, random) -> {
            assertEquals(expected, view);
            assertSame(stream, random);
            return agent.decide(view, random);
        }, stream);
        // Compare the applied action only. The next board or showdown may legitimately differ.
        int index = state.history().events().size();
        var taken = assertInstanceOf(HandEvent.ActionTaken.class, next.history().events().get(index));
        assertEquals(expected.seat(), taken.seat());
        return new Decision(taken.action(), stream.nextLong());
    }
}
