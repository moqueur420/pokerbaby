package io.pokerbaby.agents;

import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.PlayerView;

import java.util.Objects;
import java.util.OptionalDouble;
import java.util.random.RandomGenerator;

/**
 * Two-stage adapter for a versioned discrete model. Preparation and evaluation never
 * receive a generator. Only resolution can consume the acting player's stream.
 * @param descriptor fixed strategy and model versions
 */
public record ModelAdapter(AgentDescriptor descriptor) {
    /** Schema of {@link ModelInput.Features}, with chip amounts in engine units. */
    public static final String OBSERVATION_VERSION = "visible-position-v1";
    /** Indices 0 through 4 are fold, check, call, minimum wager and maximum wager. */
    public static final String ACTION_VERSION = "min-max-v1";
    /** P1 position, encoded from the acting player's observation alone. */
    public static final String HU_FEATURES_VERSION = "hu-features-v1";
    /** P1 fold, check, call, minimum, third pot, half pot, pot and maximum. */
    public static final String POT_GRID_VERSION = "pot-grid-v1";

    /** Rejects incompatible schemas before the first hand. */
    public ModelAdapter {
        checkSchemas(descriptor);
    }

    static void checkSchemas(AgentDescriptor descriptor) {
        String actions = switch (descriptor.observationVersion()) {
            case OBSERVATION_VERSION -> ACTION_VERSION;
            case HU_FEATURES_VERSION -> POT_GRID_VERSION;
            default -> throw new IllegalArgumentException("Unsupported observationVersion");
        };
        if (!actions.equals(descriptor.actionVersion())) {
            throw new IllegalArgumentException("Unsupported actionVersion for " + descriptor.observationVersion());
        }
    }

    /**
     * Prepares one active player's isolated observation and discrete action mask.
     * @param view current view before the move
     * @return a fresh immutable request
     */
    public ModelInput prepare(PlayerView view) {
        return new ModelInput(descriptor, view);
    }

    /**
     * Binds local single-position evaluation to the same prepare and resolve
     * operations used by a caller that delivers results later.
     * @param evaluator fixed evaluator for this player
     * @return synchronous player for a table or web session
     */
    public PokerAgent asAgent(SinglePositionEvaluator evaluator) {
        return new LocalAgent(this, Objects.requireNonNull(evaluator, "evaluator"));
    }

    private record LocalAgent(ModelAdapter adapter, SinglePositionEvaluator evaluator) implements PokerAgent {
        @Override
        public Action decide(PlayerView observation, RandomGenerator random) {
            ModelInput input = adapter.prepare(observation);
            return adapter.resolve(input, evaluator.evaluate(input), random).action();
        }
    }

    /**
     * Verifies the response against the original request before any sampling.
     * @param input original request
     * @param output result of evaluating that request
     * @param random acting player's generator for this hand
     * @return selected action, input and any accompanying estimates
     * @throws IllegalArgumentException if the request, versions or response are incompatible
     */
    public Decision resolve(ModelInput input, ModelOutput output, RandomGenerator random) {
        Objects.requireNonNull(random, "random");
        validate(input, output);
        return switch (output) {
            case ModelOutput.Selected selected ->
                    new Decision(input, selected.index(), selected.logProb(), selected.value());
            case ModelOutput.Policy policy -> sample(policy, random);
        };
    }

    /**
     * Checks every possible choice without advancing a generator. A batch caller can
     * validate the entire response set before resolving the first position.
     * @param input original input, compared by identity
     * @param output proposed selection or masked distribution
     * @throws IllegalArgumentException for incompatible versions, actions or estimates
     */
    public void validate(ModelInput input, ModelOutput output) {
        Objects.requireNonNull(output, "Missing model output");
        if (output.input() != input) {
            throw new IllegalArgumentException("Response belongs to another request");
        }
        if (!descriptor.equals(input.descriptor()) || !descriptor.equals(output.descriptor())) {
            throw new IllegalArgumentException("Incompatible model descriptor");
        }
        switch (output) {
            case ModelOutput.Selected selected ->
                    checkSelection(input, selected.index(), selected.logProb(), selected.value());
            case ModelOutput.Policy policy -> {
                checkValue(policy.value());
                checkWeights(policy);
            }
        }
    }

    private static void checkWeights(ModelOutput.Policy policy) {
        var weights = policy.weights();
        var input = policy.input();
        if (weights.size() != input.mask().size()) {
            throw new IllegalArgumentException("Expected one weight per action index");
        }
        double total = 0;
        for (int i = 0; i < weights.size(); i++) {
            double weight = weights.get(i);
            if (!Double.isFinite(weight) || weight < 0 || weight > 0 && !input.mask().get(i)) {
                throw new IllegalArgumentException("Invalid action weight at index " + i);
            }
            total += weight;
        }
        if (total == 0 || !Double.isFinite(total)) {
            throw new IllegalArgumentException("Expected a positive finite sum of weights");
        }
    }

    private static Decision sample(ModelOutput.Policy policy, RandomGenerator random) {
        var weights = policy.weights();
        var input = policy.input();
        int last = -1;
        double total = 0;
        for (int i = 0; i < weights.size(); i++) {
            if (weights.get(i) > 0) last = i;
            total += weights.get(i);
        }
        // One draw for a policy. The final positive interval includes any rounding remainder.
        double target = random.nextDouble();
        double cumulative = 0;
        int index = 0;
        while (index < last) {
            cumulative += weights.get(index);
            if (target < cumulative / total) break;
            index++;
        }
        double logProb = StrictMath.log(weights.get(index)) - StrictMath.log(total);
        return new Decision(input, index, OptionalDouble.of(logProb), policy.value());
    }

    private static void checkSelection(ModelInput input, int index, OptionalDouble logProb, OptionalDouble value) {
        input.action(index);
        if (logProb.isPresent() && (!Double.isFinite(logProb.getAsDouble()) || logProb.getAsDouble() > 0)) {
            throw new IllegalArgumentException("Invalid logProb");
        }
        checkValue(value);
    }

    private static void checkValue(OptionalDouble value) {
        if (value.isPresent() && !Double.isFinite(value.getAsDouble())) {
            throw new IllegalArgumentException("Invalid value");
        }
    }

    /**
     * Result retained by the caller until the engine accepts the action.
     * @param input original request, including mask and index mapping
     * @param index selected index
     * @param logProb optional natural log of the selected probability after masking
     * @param value optional pre-decision estimate for the acting player
     */
    public record Decision(ModelInput input, int index, OptionalDouble logProb, OptionalDouble value) {
        /** Checks the action and available estimates before returning them. */
        public Decision {
            checkSelection(input, index, logProb, value);
        }

        /**
         * Translates the chosen index into an engine action.
         * @return legal action for the original position
         */
        public Action action() {
            return input.action(index);
        }
    }
}
