package io.pokerbaby.agents.client;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.agents.AgentTurn;
import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.ModelOutput;
import io.pokerbaby.agents.SinglePositionEvaluator;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.SeatChips;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Аг-10 and Аг-13. Exercise both paths using the public API of a registered model. */
class ModelFactoryTest {
    private static final String ID = "local-v1";
    private static final AgentDescriptor MODEL = new AgentDescriptor(ID,
            ModelAdapter.OBSERVATION_VERSION, ModelAdapter.ACTION_VERSION,
            Optional.empty(), Optional.empty(), Optional.empty());

    @Test
    void registrationPreservesBothPathsWithoutConstructingAnEvaluatorForDeferredUse() {
        var creations = new AtomicInteger();
        var evaluations = new AtomicInteger();
        var registry = AgentRegistry.standard();
        registry.register(new AgentFactory.Model(MODEL, () -> {
            creations.incrementAndGet();
            return request -> {
                evaluations.incrementAndGet();
                int index = request.features().legalActions().canCheck() ? 1 : 2;
                return new ModelOutput.Selected(request, MODEL, index, OptionalDouble.empty(), OptionalDouble.empty());
            };
        }));
        registry.freeze();

        var factory = assertInstanceOf(AgentFactory.Model.class, registry.require(ID));
        var adapter = factory.createAdapter();
        assertNotSame(adapter, factory.createAdapter());
        var start = HandEngine.start(GameConfig.DEFAULT, new HandMeta("hand", List.of("A", "B")),
                SeatChips.of(10_000, 10_000), 0, Deck.shuffled(42));
        var input = adapter.prepare(start.viewFor(0));
        assertEquals(MODEL, input.descriptor());
        var output = SinglePositionEvaluator.uniform(MODEL).evaluate(input);
        var decision = adapter.resolve(input, output, new Random(7));
        HandEngine.apply(start, 0, decision.action());
        assertEquals(0, creations.get());

        var players = registry.createPlayers(ID, ID);
        assertEquals(2, creations.get());
        assertNotSame(players.a(), players.b());
        var next = AgentTurn.play(start, 0, players.a(), new Random(7));
        assertEquals(HandEngine.apply(start, 0, Action.call()), next);
        var flop = AgentTurn.play(next, 1, players.b(), new Random(11));
        assertEquals(HandEngine.apply(next, 1, Action.check()), flop);
        assertEquals(2, evaluations.get());
    }

    @Test
    void rejectsUnsupportedSchemasBeforeCreatingPlayers() {
        var wrongActions = new AgentDescriptor(ID, ModelAdapter.OBSERVATION_VERSION, "unknown-v1",
                Optional.empty(), Optional.empty(), Optional.empty());
        assertThrows(IllegalArgumentException.class, () -> new ModelAdapter(AgentDescriptor.standard(ID)));
        assertThrows(IllegalArgumentException.class, () ->
                new AgentFactory.Model(wrongActions, () -> SinglePositionEvaluator.uniform(MODEL)));
    }

    @Test
    void failedOrMissingEvaluationNeverTriggersAFallbackMove() {
        var start = HandEngine.start(GameConfig.DEFAULT, new HandMeta("hand", List.of("A", "B")),
                SeatChips.of(10_000, 10_000), 0, Deck.shuffled(42));
        var adapter = new ModelAdapter(MODEL);
        var broken = adapter.asAgent(input -> { throw new IllegalStateException("failed evaluation"); });
        assertThrows(IllegalStateException.class, () -> AgentTurn.play(start, 0, broken, new Random(7)));
        var missing = adapter.asAgent(input -> null);
        assertThrows(NullPointerException.class, () -> AgentTurn.play(start, 0, missing, new Random(7)));
    }
}
