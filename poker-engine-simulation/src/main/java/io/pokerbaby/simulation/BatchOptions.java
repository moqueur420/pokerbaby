package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Optional run-wide service and positive upper bounds for model evaluation.
 * @param evaluator registered compatible service
 * @param maxTables maximum number of simultaneous tables across all blocks
 * @param batchSize maximum number of compatible positions per call
 * @param collectMillis time budget to gather ready positions, in milliseconds
 * @param timeoutMillis deadline of one evaluation, in milliseconds
 */
public record BatchOptions(BatchEvaluator evaluator, int maxTables, int batchSize,
                           long collectMillis, long timeoutMillis) {
    /** Rejects invalid limits before a run can create threads or output files. */
    public BatchOptions {
        if (evaluator == null) throw invalid("evaluator");
        if (maxTables <= 0) throw invalid("maxTables");
        if (batchSize <= 0) throw invalid("batchSize");
        if (collectMillis <= 0) throw invalid("collectMillis");
        if (timeoutMillis <= 0) throw invalid("timeoutMillis");
    }

    private static SimulationException invalid(String field) {
        return new SimulationException(2, "Invalid batch." + field, null);
    }

    long collectNanos() {
        return TimeUnit.MILLISECONDS.toNanos(collectMillis);
    }

    Map<String, Object> fields() {
        return Map.of("mode", "batch", "maxTables", maxTables, "batchSize", batchSize,
                "collectMillis", collectMillis, "timeoutMillis", timeoutMillis);
    }

    void validate(RunConfig config, AgentRegistry registry) {
        for (var id : List.of(config.agentA(), config.agentB())) {
            if (registry.require(id) instanceof AgentFactory.Model factory) {
                try {
                    if (evaluator.supports(factory.descriptor())) continue;
                } catch (RuntimeException error) {
                    throw new SimulationException(2, "Cannot check batch evaluator for " + id, error);
                }
                throw new SimulationException(2, "Missing compatible batch evaluator for " + id, null);
            }
        }
    }
}
