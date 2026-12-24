package io.pokerbaby.agents;

import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.PlayerView;

import java.util.random.RandomGenerator;

/** Synchronous strategy owned by one participant. */
@FunctionalInterface
public interface PokerAgent {
    /**
     * Chooses one legal action using only this view, fixed configuration and the
     * supplied generator. The caller applies the action through the engine.
     * @param observation acting player's view immediately before the decision
     * @param random this participant's random stream for the current hand
     * @return non-null action with any wager expressed as a street total
     */
    Action decide(PlayerView observation, RandomGenerator random);
}
