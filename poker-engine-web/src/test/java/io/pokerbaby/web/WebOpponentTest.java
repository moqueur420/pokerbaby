package io.pokerbaby.web;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.ModelInput;
import io.pokerbaby.agents.ModelOutput;
import io.pokerbaby.agents.SinglePositionEvaluator;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandEvent;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.PlayerView;
import io.pokerbaby.engine.SeatChips;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static io.pokerbaby.web.GameSessionTest.send;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Аг-09 and Аг-14. The opponent is selected per table and instantiated per match. */
class WebOpponentTest {
    static final AgentDescriptor MODEL = new AgentDescriptor("web-test-v1",
            ModelAdapter.OBSERVATION_VERSION, ModelAdapter.ACTION_VERSION,
            Optional.empty(), Optional.empty(), Optional.empty());

    @Test
    void heuristicAndModelUseOnlyTheirOwnSeatAndIndependentStreams() {
        var heuristic = GameSession.DEFAULT_OPPONENT;
        assertEquals(AgentDescriptor.standard("heuristic-v1"), heuristic.descriptor());
        var views = new ArrayList<PlayerView>();
        var decisions = new Random(7);
        var decks = new Random(42);
        var first = new GameSession(decks, decisions, new AgentFactory.Direct(heuristic.descriptor(), () -> {
            var player = heuristic.create();
            return (view, random) -> {
                views.add(view);
                assertSame(decisions, random);
                return player.decide(view, random);
            };
        }));

        var inputs = new ArrayList<ModelInput>();
        var modelDecks = new Random(42);
        var modelDecisions = new Random(7);
        var second = new GameSession(modelDecks, modelDecisions, new AgentFactory.Model(MODEL, () -> {
            var evaluator = SinglePositionEvaluator.uniform(MODEL);
            return input -> {
                inputs.add(input);
                return evaluator.evaluate(input);
            };
        }));

        var initial = first.state();
        assertNotEquals(initial.get("matchId"), second.state().get("matchId"));
        var modelState = send(second, "action", Map.of("type", "CALL"));
        assertEquals(initial, first.state());
        assertTrue(views.isEmpty());
        assertEquals(1, inputs.size());
        assertEquals(10_100L, modelState.get("pot")); // Uniform policy selects the maximum raise.
        assertEquals(List.of(), modelState.get("opponentCards"));

        var state = send(first, "action", Map.of("type", "CALL"));
        assertEquals(modelState, second.state());
        assertEquals(1, inputs.size());
        assertEquals("FLOP", state.get("street"));
        assertEquals(300L, state.get("pot")); // The original heuristic checks and bets half the pot.
        assertEquals(List.of(), state.get("opponentCards"));
        assertEquals(List.of("2s", "Jh"), state.get("holeCards"));

        var referenceDecks = new Random(42);
        var start = HandEngine.start(GameConfig.DEFAULT,
                new HandMeta((String) initial.get("handId"), List.of("human", "bot")),
                SeatChips.of(10_000, 10_000), 0, Deck.shuffled(referenceDecks));
        var option = HandEngine.apply(start, 0, Action.call());
        var flop = HandEngine.apply(option, 1, Action.check());
        assertEquals(List.of(option.viewFor(1), flop.viewFor(1)), views);
        for (var view : views) {
            assertTrue(view.opponentCards().isEmpty());
            assertFalse(view.history().events().stream().anyMatch(e -> e instanceof HandEvent.DealHole hole
                    && hole.seat() == 0));
        }
        var features = inputs.getFirst().features();
        assertEquals(1, features.seat());
        assertEquals(List.of(Card.parse("4d"), Card.parse("Th")), features.holeCards());
        assertEquals(views.getFirst().history().events(), features.history());
        assertTrue(features.board().isEmpty());

        long nextDeckDraw = referenceDecks.nextLong();
        assertEquals(nextDeckDraw, decks.nextLong());
        assertEquals(nextDeckDraw, modelDecks.nextLong());
        var expected = new Random(7);
        expected.nextDouble();
        assertEquals(expected.nextDouble(), modelDecisions.nextDouble());
        assertEquals(expected.nextDouble(), decisions.nextDouble());
    }

    @Test
    void modelIsCreatedForEachMatchAndRetainedAcrossHandsAndReplay() {
        var creations = new AtomicInteger();
        var calls = new ArrayList<Integer>();
        var model = new AgentFactory.Model(MODEL, () -> {
            int instance = creations.incrementAndGet();
            return input -> {
                calls.add(instance);
                int index = input.features().legalActions().canCheck() ? 1 : 2;
                return new ModelOutput.Selected(input, MODEL, index, OptionalDouble.empty(), OptionalDouble.empty());
            };
        });
        var first = new GameSession(new Random(42), new Random(7), model);
        var second = new GameSession(new Random(42), new Random(7), model);
        assertEquals(2, creations.get());
        send(first, "action", Map.of("type", "FOLD"));
        send(first, "next", Map.of());
        assertEquals(List.of(1), calls);
        send(first, "resume", Map.of("hand", "1", "step", "4"));
        send(first, "action", Map.of("type", "CALL"));
        assertEquals(List.of(1, 1, 1), calls);
        send(first, "new", Map.of());
        send(first, "action", Map.of("type", "CALL"));
        send(second, "action", Map.of("type", "CALL"));
        assertEquals(List.of(1, 1, 1, 3, 3, 2, 2), calls);
        assertEquals(3, creations.get());
    }

    @Test
    void failedOpponentCreationLeavesThePreviousMatchPlayable() {
        var calls = new AtomicInteger();
        var defaultFactory = GameSession.DEFAULT_OPPONENT;
        var factory = new AgentFactory.Direct(defaultFactory.descriptor(), () -> {
            if (calls.incrementAndGet() > 1) throw new IllegalArgumentException("creation failed");
            return defaultFactory.create();
        });
        var table = new GameSession(new Random(42), new Random(7), factory);
        var before = table.state();
        assertThrows(IllegalStateException.class, () -> send(table, "new", Map.of()));
        assertEquals(before, table.state());
        assertEquals(300L, send(table, "action", Map.of("type", "CALL")).get("pot"));
    }

    @Test
    void cannotGiveTheDeckGeneratorToAnAgent() {
        var shared = new Random(42);
        assertThrows(IllegalArgumentException.class, () -> new GameSession(shared, shared));
    }
}
