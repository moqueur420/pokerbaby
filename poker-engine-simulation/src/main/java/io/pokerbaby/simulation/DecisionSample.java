package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.ModelInput;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.LegalActions;

import java.util.Optional;

/**
 * An accepted action with the acting player's isolated, pre-decision observation.
 * The first four fields form the key within a run. Intermediate reward is zero.
 * @param unit zero-based independent unit
 * @param leg side of a pair, zero otherwise
 * @param handIndex zero-based hand within a match, zero otherwise
 * @param decisionIndex zero-based action within the hand
 * @param player logical player A or B
 * @param seat physical seat before the action
 * @param descriptor fixed versions for this decision
 * @param observation pre-action data without identifiers, private opponent cards or outcomes
 * @param action exact action accepted by the engine
 * @param model original input, mask, mapping, index and available estimates for a model turn only
 */
public record DecisionSample(long unit, int leg, long handIndex, int decisionIndex,
                             String player, int seat, AgentDescriptor descriptor,
                             ModelInput.Features observation, Action action,
                             Optional<ModelAdapter.Decision> model) {
    /**
     * Returns the pre-action options, including the inclusive bet or raise range.
     * @return legal core actions
     */
    public LegalActions legalActions() {
        return observation.legalActions();
    }
}
