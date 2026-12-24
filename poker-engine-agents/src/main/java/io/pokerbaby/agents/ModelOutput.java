package io.pokerbaby.agents;

import java.util.List;
import java.util.Objects;
import java.util.OptionalDouble;

/** Evaluation of one request, with the identity of the model that actually ran. */
public sealed interface ModelOutput {
    /**
     * Identifies the evaluated position separately from its features.
     * @return original request object
     */
    ModelInput input();

    /**
     * Identifies the evaluator's fixed configuration.
     * @return actual strategy, schema and weights
     */
    AgentDescriptor descriptor();

    /**
     * Reports the optional position value.
     * @return estimate from the acting player's perspective before action selection
     */
    OptionalDouble value();

    /**
     * A deterministic selection requiring no random draw.
     * @param input original evaluation request
     * @param descriptor actual model versions
     * @param index chosen action index
     * @param logProb optional natural log of the masked action probability
     * @param value optional pre-decision value
     */
    record Selected(ModelInput input, AgentDescriptor descriptor, int index,
                    OptionalDouble logProb, OptionalDouble value) implements ModelOutput {
        /** Requires explicit optionals even when the evaluator supplies no estimates. */
        public Selected {
            Objects.requireNonNull(input, "input");
            Objects.requireNonNull(descriptor, "descriptor");
            Objects.requireNonNull(logProb, "logProb");
            Objects.requireNonNull(value, "value");
        }
    }

    /**
     * Nonnegative, masked action weights for local sampling by the acting player.
     * @param input original evaluation request
     * @param descriptor actual model versions
     * @param weights one finite weight per index, zero for disabled indices
     * @param value optional pre-decision value
     */
    record Policy(ModelInput input, AgentDescriptor descriptor, List<Double> weights,
                  OptionalDouble value) implements ModelOutput {
        /** Copies the weights before delivery or deferred resolution. */
        public Policy {
            Objects.requireNonNull(input, "input");
            Objects.requireNonNull(descriptor, "descriptor");
            weights = List.copyOf(weights);
            Objects.requireNonNull(value, "value");
        }
    }
}
