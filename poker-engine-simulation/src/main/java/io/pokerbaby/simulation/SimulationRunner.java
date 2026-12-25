package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandHistory;
import io.pokerbaby.engine.MatchState;
import io.pokerbaby.engine.SeatChips;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Consumer;

/** Java entry point for reproducible PB1 simulations. */
public final class SimulationRunner {
    private SimulationRunner() {}

    /**
     * Plays match zero between two independent random-v1 players for the demo.
     * @param seed PB1 root seed
     * @param maxHands positive limit on hands
     * @param output receives each settled hand in order
     * @return final match, possibly stopped at the limit
     */
    public static MatchState playMatch(long seed, long maxHands, Consumer<HandHistory> output) {
        Objects.requireNonNull(output, "output");
        var config = new RunConfig("match", 1, seed, "random-v1", "random-v1",
                SeatChips.of(10_000, 10_000), 0, GameConfig.DEFAULT, 1, 1, "all", 0, maxHands);
        var player = new UnitPlayer(config, AgentRegistry.standard());
        try {
            return player.match(0, new Summary(), (unit, history) -> output.accept(history));
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
