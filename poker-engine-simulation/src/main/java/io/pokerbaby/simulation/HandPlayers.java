package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.PokerAgent;
import io.pokerbaby.agents.SinglePositionEvaluator;

import java.util.Objects;

/** Player instances live for a single independent hand, leg or match. */
record HandPlayers(Player a, Player b) {
    sealed interface Player permits Direct, Model {
        AgentDescriptor descriptor();
    }

    record Direct(AgentDescriptor descriptor, PokerAgent agent) implements Player {}

    record Model(ModelAdapter adapter, SinglePositionEvaluator evaluator) implements Player {
        @Override public AgentDescriptor descriptor() {
            return adapter.descriptor();
        }
    }

    static HandPlayers create(AgentFactory first, AgentFactory second, long unit, int leg) {
        Player a = create(first, unit, leg, "A");
        Player b = create(second, unit, leg, "B");
        if (a instanceof Direct x && b instanceof Direct y && x.agent() == y.agent()) {
            throw new SimulationException(3, "Players cannot share an agent instance", null,
                    unit, leg, 0L, null, "B", b.descriptor().agentId());
        }
        return new HandPlayers(a, b);
    }

    private static Player create(AgentFactory factory, long unit, int leg, String actor) {
        try {
            if (factory instanceof AgentFactory.Model model) {
                return new Model(model.createAdapter(), Objects.requireNonNull(model.evaluators().get()));
            }
            return new Direct(factory.descriptor(), Objects.requireNonNull(factory.create()));
        } catch (RuntimeException error) {
            throw new SimulationException(3, "Agent factory failed", error, unit, leg, 0L,
                    null, actor, factory.descriptor().agentId());
        }
    }
}
