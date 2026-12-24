package io.pokerbaby.agents;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Per-run catalogue keyed by exact, case-sensitive strategy IDs. Register all
 * factories and {@link #freeze()} before resolving participants. No player
 * instances are cached by the registry.
 */
public final class AgentRegistry {
    private final Map<String, AgentFactory> factories = new HashMap<>();
    private boolean frozen;

    /** Creates an empty registry for application-supplied factories. */
    public AgentRegistry() {
    }

    /**
     * Registers calling-v1, random-v1, tight-v1, aggressive-v1 and heuristic-v1.
     * Additional strategies may be registered before calling {@link #freeze()}.
     * @return a fresh, open registry with all five built-in strategies
     */
    public static AgentRegistry standard() {
        var registry = new AgentRegistry();
        StandardAgent.registerAll(registry);
        return registry;
    }

    /**
     * Registers a factory under its descriptor's strategy ID. The registry
     * captures the descriptor once, before any player is constructed.
     * @param factory factory with a fixed descriptor
     * @throws IllegalArgumentException if the ID is already registered
     * @throws IllegalStateException if this registry is frozen
     */
    public void register(AgentFactory factory) {
        Objects.requireNonNull(factory, "factory");
        // Keep application callbacks outside the registry lock.
        var entry = switch (factory) {
            case AgentFactory.Direct direct -> direct;
            case AgentFactory.Model model -> model;
            default -> new AgentFactory.Direct(factory.descriptor(), factory::create);
        };
        String id = entry.descriptor().agentId();
        synchronized (this) {
            if (frozen) {
                throw new IllegalStateException("Agent registry is frozen");
            }
            if (factories.putIfAbsent(id, entry) != null) {
                throw new IllegalArgumentException("Duplicate agentId: " + id);
            }
        }
    }

    /** Permanently closes registration. Repeated calls have no effect. */
    public synchronized void freeze() {
        frozen = true;
    }

    /**
     * Resolves a strategy without creating any players.
     * @param agentId exact strategy ID including its version
     * @return factory bound to the descriptor captured at registration
     * @throws IllegalStateException if registration is still open
     * @throws IllegalArgumentException if the strategy is unknown
     */
    public synchronized AgentFactory require(String agentId) {
        if (!frozen) {
            throw new IllegalStateException("Freeze the agent registry before selecting players");
        }
        AgentFactory factory = factories.get(Objects.requireNonNull(agentId, "agentId"));
        if (factory == null) {
            throw new IllegalArgumentException("Unknown agentId: " + agentId);
        }
        return factory;
    }

    /**
     * Resolves both IDs before invoking either constructor. Call once per
     * independent hand, once per leg of a pair, or once at the start of a match.
     * @param agentA strategy of logical player A
     * @param agentB strategy of logical player B, possibly the same as A's
     * @return two independently constructed players in logical order
     * @throws IllegalArgumentException if either ID is unknown
     * @throws IllegalStateException if registration is open or a factory returns
     *         null or shares a single player between participants
     */
    public Players createPlayers(String agentA, String agentB) {
        AgentFactory a = require(agentA);
        AgentFactory b = require(agentB);
        return new Players(a.create(), b.create());
    }

    /**
     * Participants in logical order, independent of seat assignment.
     * @param a agent of player A
     * @param b agent of player B
     */
    public record Players(PokerAgent a, PokerAgent b) {
        /** Rejects null or shared instances. */
        public Players {
            Objects.requireNonNull(a, "a");
            Objects.requireNonNull(b, "b");
            if (a == b) {
                throw new IllegalStateException("Players A and B cannot share one agent instance");
            }
        }
    }
}
