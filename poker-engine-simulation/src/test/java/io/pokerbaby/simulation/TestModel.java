package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.ModelInput;
import io.pokerbaby.agents.ModelOutput;
import io.pokerbaby.agents.SinglePositionEvaluator;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class TestModel implements BatchEvaluator {
    static final AgentDescriptor MODEL = descriptor("test-v1", "a");
    static final AgentDescriptor SECOND = descriptor("second-v1", "b");
    static final AgentFactory.Model FACTORY = factory(MODEL);
    final AtomicInteger largest = new AtomicInteger();
    private final Evaluation evaluation;

    @FunctionalInterface
    interface Evaluation {
        List<Reply> evaluate(List<HandStepper.Evaluation> requests) throws Exception;
    }

    TestModel() {
        this(TestModel::reverse);
    }

    TestModel(Evaluation evaluation) {
        this.evaluation = evaluation;
    }

    static AgentDescriptor descriptor(String name, String weights) {
        return new AgentDescriptor(name, ModelAdapter.OBSERVATION_VERSION, ModelAdapter.ACTION_VERSION,
                Optional.of("v1"), Optional.of(weights.repeat(64)), Optional.empty());
    }

    static AgentFactory.Model factory(AgentDescriptor model) {
        return new AgentFactory.Model(model, () -> SinglePositionEvaluator.uniform(model));
    }

    static AgentRegistry registry() {
        var registry = AgentRegistry.standard();
        registry.register(FACTORY);
        registry.register(factory(SECOND));
        return registry;
    }

    static Reply uniform(HandStepper.Evaluation request) {
        var output = SinglePositionEvaluator.uniform(request.input().descriptor()).evaluate(request.input());
        return new Reply(request.requestId(), output);
    }

    static ModelOutput selected(ModelInput input, int index) {
        return new ModelOutput.Selected(input, input.descriptor(), index, OptionalDouble.of(-0.25),
                OptionalDouble.of(0.75));
    }

    static List<Reply> reverse(List<HandStepper.Evaluation> requests) {
        var replies = new ArrayList<Reply>();
        for (var request : requests.reversed()) replies.add(uniform(request));
        return replies;
    }

    @Override public boolean supports(AgentDescriptor descriptor) {
        return descriptor.equals(MODEL) || descriptor.equals(SECOND);
    }

    @Override public List<Reply> evaluate(List<HandStepper.Evaluation> requests) throws Exception {
        largest.accumulateAndGet(requests.size(), Math::max);
        assertFalse(requests.isEmpty());
        assertEquals(1, requests.stream().map(row -> row.input().descriptor()).distinct().count());
        assertEquals(requests.size(), requests.stream().map(HandStepper.Evaluation::requestId).distinct().count());
        return evaluation.evaluate(requests);
    }

    BatchOptions options(int size) {
        return new BatchOptions(this, 16, size, 1000, 5000);
    }
}
