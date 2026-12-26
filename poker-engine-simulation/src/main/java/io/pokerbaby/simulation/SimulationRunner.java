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
        return run(configFile, directory, registry, null);
    }

    /**
     * Runs agent factories with optional batched model evaluation.
     * @param configFile version 1 JSON configuration
     * @param directory new or empty output directory
     * @param registry available player factories
     * @param batch service and limits, or null for local evaluation
     * @return counts and digest of the completed run
     * @throws SimulationException on invalid input, execution or output failure
     */
    public static Result run(Path configFile, Path directory, AgentRegistry registry, BatchOptions batch) {
        return run(configFile, directory, registry, batch, null);
    }

    /**
     * Plays an entire series with independently optional model evaluation and experience collection.
     * @param configFile version 1 JSON configuration
     * @param directory new or empty output directory
     * @param registry available player factories
     * @param batch service and limits, or null for local evaluation
     * @param experience per-block sink factory, or null to disable collection
     * @return counts and digest of the completed run
     * @throws SimulationException on invalid input, execution or output failure
     */
    public static Result run(Path configFile, Path directory, AgentRegistry registry, BatchOptions batch,
                             ExperienceSink.Factory experience) {
        return runObserved(configFile, directory, registry, batch, experience, null);
    }

    @FunctionalInterface
    interface Progress {
        void confirmed(long units) throws IOException;
    }

    // Package-private instrumentation for the load profiles, after atomic publication only.
    static Result runObserved(Path configFile, Path directory, AgentRegistry registry, BatchOptions batch,
                              ExperienceSink.Factory experience, Progress progress) {
        SimulationException.checkInterrupted();
        RunConfig config = RunConfig.load(configFile, registry);
        if (batch != null) batch.validate(config, registry);
        try {
            var manifest = new RunManifest(directory, config, registry, batch, experience);
            var lock = RunLock.acquire(directory, true);
            try (lock) {
                return execute(directory, manifest, registry, batch, experience, null, progress);
            }
        } catch (IOException ex) {
            throw SimulationException.io(ex);
        }
    }

    /**
     * Continues an interrupted standard run with its last worker count.
     * @param directory existing run directory
     * @return counts and digest of the complete series
     * @throws SimulationException on invalid, incompatible, corrupt or completed input
     */
    public static Result resume(Path directory) {
        return resume(directory, null, AgentRegistry.standard(), null, null);
    }

    /**
     * Continues a standard run with a new number of workers.
     * @param directory existing run directory
     * @param threads positive worker count up to 256
     * @return counts and digest of the complete series
     * @throws SimulationException on invalid input or execution failure
     */
    public static Result resume(Path directory, int threads) {
        return resume(directory, threads, AgentRegistry.standard(), null, null);
    }

    /**
     * Verifies the saved run and resumes at its first uncommitted block.
     * The entire prefix is read and checked before any new players are created.
     * @param directory interrupted or failed run directory
     * @param threads new worker count, or null to keep the previous count
     * @param registry factories with the original versions and checksums
     * @param batch optional compatible evaluation service and new limits
     * @param experience original sink schema and settings, or null if disabled
     * @return counts and digest of the entire series, including the verified prefix
     * @throws SimulationException if the run is busy, completed, incompatible, corrupt or fails
     */
    public static Result resume(Path directory, Integer threads, AgentRegistry registry, BatchOptions batch,
                                ExperienceSink.Factory experience) {
        SimulationException.checkInterrupted();
        if (threads != null && (threads < 1 || threads > 256)) {
            throw new SimulationException(2, "Invalid threads", null);
        }
        try {
            var lock = RunLock.acquire(directory, false);
            try (lock) {
                var manifest = RunManifest.resume(directory, threads, registry, batch, experience);
                if (batch != null) batch.validate(manifest.config(), registry);
                var prefix = manifest.loadCheckpoint();
                prefix.verify(directory, manifest);
                return execute(directory, manifest, registry, batch, experience, prefix, null);
            }
        } catch (IOException ex) {
            throw SimulationException.io(ex);
        }
    }

    private static Result execute(Path directory, RunManifest manifest, AgentRegistry registry, BatchOptions batch,
                                  ExperienceSink.Factory experience, Checkpoint prefix, Progress progress) {
        RunConfig config = manifest.config();
        try {
            manifest.publish("RUNNING");
            Result result;
            try (var output = new RunOutput(config, directory, manifest, prefix);
                 var service = batch == null ? null : new BatchService(batch, config)) {
                var player = new UnitPlayer(config, registry);
                new BlockScheduler().run(config, output.nextBlock(),
                        block -> block.play(config, player, directory, service, experience), prepared -> {
                            output.accept(prepared);
                            if (progress != null) progress.confirmed(prepared.block().to());
                        });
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
        reproduce(directory, unit, output, registry, null);
    }

    /**
     * Replays one unit through the same model service, without publishing any files.
     * @param directory directory containing manifest.json
     * @param unit zero-based unit
     * @param output caller-owned stream for canonical NDJSON
     * @param registry registered versioned factories
     * @param batch service and limits, or null for local evaluation
     * @throws SimulationException on incompatible input, execution or output failure
     */
    public static void reproduce(Path directory, long unit, OutputStream output, AgentRegistry registry,
                                 BatchOptions batch) {
        Objects.requireNonNull(output, "output");
        try {
            RunConfig config = RunManifest.read(directory, registry);
            if (unit < 0 || unit >= config.units()) throw new SimulationException(2, "Invalid unit: " + unit, null);
            if (batch != null) batch.validate(config, registry);
            var player = new UnitPlayer(config, registry);
            // Buffer at most one pair. A match can be long, so it always streams hand by hand.
            var pair = config.mode().equals("paired") ? new ByteArrayOutputStream() : null;
            OutputStream destination = pair == null ? output : pair;
            try (var service = batch == null ? null : new BatchService(batch, config)) {
                player.play(unit, unit + 1, new Summary(), (k, history) -> {
                    destination.write(HandHistoryJson.write(history));
                    destination.write('\n');
                }, service);
            }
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
        return player.playLocal(0, new Summary(), (unit, history) -> output.accept(history));
    }
}
