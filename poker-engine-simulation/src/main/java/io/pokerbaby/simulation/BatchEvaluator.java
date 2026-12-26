package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.ModelOutput;

import java.util.List;

/**
 * Evaluates one or more independent positions of the same version. The runner
 * serializes calls per run. Implementations should honor interruption and must
 * never depend on other rows, request order, timing or the size of the batch.
 */
public interface BatchEvaluator {
    /**
     * Checks the exact model and schema versions before any worker starts.
     * @param descriptor fixed version selected by a model factory
     * @return whether this service can evaluate that version
     */
    boolean supports(AgentDescriptor descriptor);

    /**
     * Evaluates an immutable list. Echo the original key, input and descriptor
     * for each row, in any order. Neither a table nor a generator is exposed.
     * @param requests nonempty list of pending positions
     * @return exactly one reply per request
     * @throws Exception when evaluation cannot complete
     */
    List<Reply> evaluate(List<HandStepper.Evaluation> requests) throws Exception;

    /**
     * One response, addressed independently of its position in the list.
     * @param requestId original opaque delivery key
     * @param output versioned model result for the original input
     */
    record Reply(HandStepper.RequestId requestId, ModelOutput output) {}
}
