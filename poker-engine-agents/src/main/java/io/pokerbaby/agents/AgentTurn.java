package io.pokerbaby.agents;

import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandState;

import java.util.Objects;
import java.util.random.RandomGenerator;

/** Runs one synchronous decision, keeping full hand state on the caller's side. */
public final class AgentTurn {
    private AgentTurn() {
    }

    /**
     * Calls the assigned player once and lets the engine validate and apply the
     * action. Completed hands pass through without a decision or a random draw.
     * Agent and engine errors propagate to the caller without a fallback action.
     * @param state current hand before the decision
     * @param seat seat assigned to this player
     * @param agent player at that seat
     * @param random this player's own stream for this hand
     * @return the resulting hand, or the original hand if already complete
     * @throws IllegalArgumentException if another seat must act
     * @throws IllegalStateException if the agent returns no action
     */
    public static HandState play(HandState state, int seat, PokerAgent agent, RandomGenerator random) {
        if (state.isComplete()) return state;
        if (state.actingSeat().orElseThrow() != seat) {
            throw new IllegalArgumentException("Agent seat does not match the acting seat");
        }
        Action action = agent.decide(state.viewFor(seat), Objects.requireNonNull(random, "random"));
        if (action == null) {
            throw new IllegalStateException("Agent returned no action");
        }
        return HandEngine.apply(state, seat, action);
    }
}
