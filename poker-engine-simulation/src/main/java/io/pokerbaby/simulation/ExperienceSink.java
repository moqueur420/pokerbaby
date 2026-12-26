package io.pokerbaby.simulation;

import java.io.IOException;
import java.util.Map;
import java.util.TreeMap;

/**
 * Block-local receiver of uncommitted records. Return one compact JSON object per
 * callback, without line breaks. Calls for different units may interleave. The
 * runner orders the output, closes the sink and publishes the file via checkpoint.
 * Do not publish from a callback, depend on call order or retain the entire run.
 */
public interface ExperienceSink extends AutoCloseable {
    /**
     * Receives a decision after the engine accepted it.
     * @param sample pre-action observation and applied action
     * @return one record including its stable key
     * @throws IOException if the record cannot be stored
     */
    String decision(DecisionSample sample) throws IOException;

    /**
     * Receives a terminal reward after all payouts.
     * @param end final chip changes and seat mapping
     * @return one record including its stable key
     * @throws IOException if the record cannot be stored
     */
    String handEnd(HandEnd end) throws IOException;

    /**
     * Releases resources on success, cancellation or failure.
     * @throws IOException if finalizing the block failed
     */
    @Override default void close() throws IOException {}

    /** Creates independent receivers, potentially from several workers at once. */
    @FunctionalInterface
    interface Opener {
        /**
         * Opens a receiver for one unconfirmed block.
         * @param block zero-based block number
         * @return a fresh receiver
         * @throws IOException if the receiver could not be opened
         */
        ExperienceSink open(long block) throws IOException;
    }

    /**
     * Immutable run registration. The version and parameters must identify the
     * record format and any settings that influence the generated data.
     * @param schemaVersion schema identifier persisted in manifest and checkpoint
     * @param parameters public settings or checksums
     * @param opener creator of a receiver per active block
     */
    record Factory(String schemaVersion, Map<String, String> parameters, Opener opener) {
        /** Validates and freezes the stored settings. */
        public Factory {
            if (schemaVersion == null || schemaVersion.isBlank() || parameters == null || opener == null) {
                throw new SimulationException(2, "Invalid experience registration", null);
            }
            parameters = Map.copyOf(parameters);
        }

        Map<String, Object> fields() {
            return Map.of("mode", "ndjson", "schemaVersion", schemaVersion, "parameters", new TreeMap<>(parameters));
        }
    }

    /**
     * Selects the reference file sink for all observations, actions and terminal results.
     * @return factory writing UTF-8 experience.ndjson inside each block
     */
    static Factory ndjson() {
        return new Factory("experience-v1", Map.of(), block -> new NdjsonExperience());
    }

    /**
     * Includes the exact P1 tensor used to make each model decision.
     * @return factory for training, with the original direct-agent and hand-end records
     */
    static Factory ppo() {
        return new Factory("ppo-experience-v1", Map.of(), block -> new NdjsonExperience(true));
    }
}
