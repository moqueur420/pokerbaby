package io.pokerbaby.agents;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Factory for synchronous decisions. Implement this interface or use
 * {@link Direct} with a constructor reference. A factory must support concurrent
 * calls and keep its configuration fixed for the duration of a run.
 */
public interface AgentFactory {
    /**
     * Describes the fixed configuration without creating a player.
     * @return immutable identity for this registration
     */
    AgentDescriptor descriptor();

    /**
     * Creates a synchronous player for an independent hand, a pair leg or an
     * entire match. Calls for different participants must return distinct objects.
     * @return a fresh player
     */
    PokerAgent create();

    /**
     * Factory for direct, synchronous decisions. The supplier must support
     * concurrent calls and must never share player state or random streams.
     * @param descriptor fixed strategy and configuration versions
     * @param constructor creator of a new player on each call
     */
    record Direct(AgentDescriptor descriptor, Supplier<? extends PokerAgent> constructor) implements AgentFactory {
        /** Checks the descriptor and constructor without invoking the supplier. */
        public Direct {
            Objects.requireNonNull(descriptor, "descriptor");
            Objects.requireNonNull(constructor, "constructor");
        }

        @Override
        public PokerAgent create() {
            PokerAgent agent = constructor.get();
            if (agent == null) {
                throw new IllegalStateException("Factory returned null for " + descriptor.agentId());
            }
            return agent;
        }
    }
}
