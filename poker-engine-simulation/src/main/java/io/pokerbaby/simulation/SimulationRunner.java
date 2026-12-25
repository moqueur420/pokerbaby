package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandHistory;
import io.pokerbaby.engine.MatchState;
import io.pokerbaby.engine.SeatChips;
import io.pokerbaby.engine.json.HandHistoryJson;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Consumer;

/** Java entry point for reproducible PB1 simulations. */
public final class SimulationRunner {
    private SimulationRunner() {}

    /**
     * Opens the first hand of a unit for manual stepping. No run files are written.
     * @param configFile version 1 JSON configuration
     * @param unit zero-based unit
     * @param registry available player factories
     * @return the controller of the first hand, already at its first request or settlement
     * @throws SimulationException if the configuration, unit or player is invalid
     */
    public static HandStepper startHand(Path configFile, long unit, AgentRegistry registry) {
        return new UnitPlayer(RunConfig.load(configFile, registry), registry).firstHand(unit);
    }

    /**
     * Completed run. The detailed chip and match statistics are stored in summary.json.
     * @param units whole units played
     * @param hands settled hands, including hands omitted from the export
     * @param decisions actions in those hands
     * @param resultsSha256 lowercase digest of the ordered binary hand hashes
     */
    public record Result(long units, long hands, long decisions, String resultsSha256) {}

    /**
     * Runs a configuration with the five built-in strategies.
     * @param configFile version 1 JSON configuration
     * @param directory new or empty output directory
     * @return counts and digest of the completed run
     * @throws SimulationException on invalid input, execution or output failure
     */
    public static Result run(Path configFile, Path directory) {
        return run(configFile, directory, AgentRegistry.standard());
    }

    /**
     * Plays the requested units. The supplied registry is frozen before the first hand.
     * @param configFile version 1 JSON configuration
     * @param directory new or empty output directory
     * @param registry available player factories
     * @return counts and digest of the completed run
     * @throws SimulationException on invalid input, execution or output failure
     */
    public static Result run(Path configFile, Path directory, AgentRegistry registry) {
        SimulationException.checkInterrupted();
        RunConfig config = RunConfig.load(configFile, registry);
        RunManifest manifest;
        try {
            manifest = new RunManifest(directory, config, registry);
            RunFiles.reserve(directory);
        } catch (IOException ex) {
            throw SimulationException.io(ex);
        }
        try {
            manifest.publish("RUNNING");
            Result result;
            try (var output = new RunOutput(config, directory)) {
                var player = new UnitPlayer(config, registry);
                long count = Math.ceilDiv(config.units(), config.blockSize());
                for (long b = 0; b < count; b++) {
                    output.accept(Block.at(config, b).play(config, player, directory));
                }
                result = output.finish();
            }
            SimulationException.checkInterrupted();
            manifest.publish("COMPLETED");
            return result;
        } catch (IOException | RuntimeException ex) {
            var failure = SimulationException.failure(ex);
            manifest.failed(failure);
            throw failure;
        }
    }

    /**
     * Replays one unit with built-in agents without changing any run files.
     * @param directory directory containing manifest.json
     * @param unit zero-based unit
     * @param output caller-owned stream for canonical NDJSON
     * @throws SimulationException on incompatible input, execution or output failure
     */
    public static void reproduce(Path directory, long unit, OutputStream output) {
        reproduce(directory, unit, output, AgentRegistry.standard());
    }

    /**
     * Replays all legs or hands of a unit even when its history was not exported.
     * @param directory directory containing manifest.json
     * @param unit zero-based unit
     * @param output caller-owned stream for canonical NDJSON
     * @param registry available factories, checked against both saved descriptors
     * @throws SimulationException on incompatible input, execution or output failure
     */
    public static void reproduce(Path directory, long unit, OutputStream output, AgentRegistry registry) {
        Objects.requireNonNull(output, "output");
        try {
            RunConfig config = RunManifest.read(directory, registry);
            var player = new UnitPlayer(config, registry);
            // Buffer at most one pair. A match can be long, so it always streams hand by hand.
            var pair = config.mode().equals("paired") ? new ByteArrayOutputStream() : null;
            OutputStream destination = pair == null ? output : pair;
            player.play(unit, new Summary(), (k, history) -> {
                destination.write(HandHistoryJson.write(history));
                destination.write('\n');
            });
            if (pair != null) pair.writeTo(output);
            output.flush();
        } catch (IOException | RuntimeException ex) {
            throw SimulationException.failure(ex);
        }
    }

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
