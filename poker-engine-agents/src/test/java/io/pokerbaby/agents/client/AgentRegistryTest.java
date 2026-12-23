package io.pokerbaby.agents.client;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.agents.PokerAgent;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.PlayerView;
import io.pokerbaby.engine.SeatChips;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.random.RandomGenerator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P0.3 Аг-10. Exercise the same public API available to an external application. */
class AgentRegistryTest {
    private static final String ID = "sample-v1";
    private static final AgentDescriptor DESCRIPTION = AgentDescriptor.standard(ID);
    private final AgentRegistry registry = new AgentRegistry();
    private final AgentFactory factory = new AgentFactory.Direct(DESCRIPTION, SampleAgent::new);

    private static final class SampleAgent implements PokerAgent {
        @Override
        public Action decide(PlayerView observation, RandomGenerator random) {
            assertTrue(observation.isMyTurn());
            return observation.legalActions().canCheck() ? Action.check() : Action.call();
        }
    }

    @Test
    void sameRegistrationCreatesIndependentPlayersThatCanActThroughCore() {
        registry.register(factory);
        registry.freeze();
        var players = registry.createPlayers(ID, ID);
        assertNotSame(players.a(), players.b());

        var start = HandEngine.start(GameConfig.DEFAULT, new HandMeta("hand", List.of("A", "B")),
                SeatChips.of(10_000, 10_000), 0, Deck.shuffled(42));
        Action call = players.a().decide(start.viewFor(0), new Random(1));
        assertEquals(Action.call(), call);
        var next = HandEngine.apply(start, 0, call);
        Action check = players.b().decide(next.viewFor(1), new Random(2));
        assertEquals(Action.check(), check);
        assertEquals(3, HandEngine.apply(next, 1, check).board().size());

        var otherLeg = registry.createPlayers(ID, ID);
        assertNotSame(players.a(), otherLeg.a());
        assertNotSame(players.b(), otherLeg.b());
    }

    @Test
    void applicationFactoryIsBoundToItsOriginalDescriptor() {
        class CustomFactory implements AgentFactory {
            private AgentDescriptor description = DESCRIPTION;

            @Override
            public AgentDescriptor descriptor() {
                return description;
            }

            @Override
            public PokerAgent create() {
                return new SampleAgent();
            }
        }

        var custom = new CustomFactory();
        registry.register(custom);
        registry.freeze();
        custom.description = AgentDescriptor.standard("sample-v2");
        assertEquals(DESCRIPTION, registry.require(ID).descriptor());
        assertThrows(IllegalArgumentException.class, () -> registry.require("sample-v2"));
        var players = registry.createPlayers(ID, ID);
        assertNotSame(players.a(), players.b());
    }

    @Test
    void duplicateIdCannotReplaceTheOriginalFactory() {
        registry.register(factory);
        var replacement = new AgentFactory.Direct(DESCRIPTION, SampleAgent::new);
        assertThrows(IllegalArgumentException.class, () -> registry.register(factory));
        assertThrows(IllegalArgumentException.class, () -> registry.register(replacement));
        registry.freeze();
        assertSame(factory, registry.require(ID));
        assertEquals(DESCRIPTION, registry.require(ID).descriptor());
    }

    @Test
    void requiresAnExactCaseSensitiveVersionedId() {
        registry.register(factory);
        registry.freeze();
        for (String id : List.of("sample", "Sample-v1", "sample-v2", "sample-v1 ", "")) {
            var failure = assertThrows(IllegalArgumentException.class, () -> registry.require(id));
            assertTrue(failure.getMessage().contains(id));
        }
    }

    @Test
    void registrationClosesBeforeSelectionAndStaysClosedForTheEntireRun() {
        registry.register(factory);
        assertThrows(IllegalStateException.class, () -> registry.createPlayers(ID, ID));
        registry.freeze();
        registry.createPlayers(ID, ID);
        registry.freeze();

        var extra = new AgentFactory.Direct(AgentDescriptor.standard("other-v1"), SampleAgent::new);
        assertThrows(IllegalStateException.class, () -> registry.register(extra));
        assertThrows(IllegalArgumentException.class, () -> registry.require("other-v1"));
        assertSame(factory, registry.require(ID));

        var anotherRun = new AgentRegistry();
        anotherRun.register(extra);
        anotherRun.freeze();
        assertSame(extra, anotherRun.require("other-v1"));
        assertThrows(IllegalArgumentException.class, () -> anotherRun.require(ID));
    }

    @Test
    void unknownSecondPlayerFailsBeforeEitherPlayerIsConstructed() {
        var creations = new AtomicInteger();
        registry.register(new AgentFactory.Direct(DESCRIPTION, () -> {
            creations.incrementAndGet();
            return new SampleAgent();
        }));
        registry.freeze();
        assertThrows(IllegalArgumentException.class, () -> registry.createPlayers(ID, "missing-v1"));
        assertEquals(0, creations.get());
    }

    @Test
    void rejectsSharedPlayerEvenAcrossDifferentRegistrations() {
        var shared = new SampleAgent();
        registry.register(new AgentFactory.Direct(DESCRIPTION, () -> shared));
        registry.register(new AgentFactory.Direct(AgentDescriptor.standard("alias-v1"), () -> shared));
        registry.freeze();
        assertThrows(IllegalStateException.class, () -> registry.createPlayers(ID, ID));
        assertThrows(IllegalStateException.class, () -> registry.createPlayers(ID, "alias-v1"));
    }

    @Test
    void nullAndFailedConstructionAreNeverReplacedWithFallbackPlayers() {
        var error = new IllegalStateException("constructor failed");
        registry.register(new AgentFactory.Direct(DESCRIPTION, () -> null));
        registry.register(new AgentFactory.Direct(AgentDescriptor.standard("broken-v1"), () -> {
            throw error;
        }));
        registry.freeze();
        assertThrows(IllegalStateException.class, () -> registry.createPlayers(ID, ID));
        assertSame(error, assertThrows(IllegalStateException.class, () -> registry.createPlayers("broken-v1", ID)));
    }

    @Test
    void rejectsMissingRegistrationData() {
        assertThrows(NullPointerException.class, () -> registry.register(null));
        assertThrows(NullPointerException.class, () -> new AgentFactory.Direct(null, SampleAgent::new));
        assertThrows(NullPointerException.class, () -> new AgentFactory.Direct(DESCRIPTION, null));
        registry.freeze();
        assertThrows(NullPointerException.class, () -> registry.require(null));
    }
}
