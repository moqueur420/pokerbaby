package io.pokerbaby.agents;

import java.util.OptionalDouble;

/** Local evaluator of one isolated position, independent of other players and requests. */
@FunctionalInterface
public interface SinglePositionEvaluator {
    /**
     * Evaluates a position without consuming player randomness.
     * @param input one prepared request
     * @return response bound to this request and the evaluator's own versions
     */
    ModelOutput evaluate(ModelInput input);

    /**
     * Creates a deterministic Java test evaluator with equal weights for all
     * enabled indices. The adapter samples the policy when the reply is resolved.
     * @param descriptor evaluator's fixed versions
     * @return a stateless evaluator requiring no model files
     */
    static SinglePositionEvaluator uniform(AgentDescriptor descriptor) {
        return input -> new ModelOutput.Policy(input, descriptor,
                input.mask().stream().map(enabled -> enabled ? 1.0 : 0.0).toList(), OptionalDouble.empty());
    }
}
