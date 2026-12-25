import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.SinglePositionEvaluator;
import io.pokerbaby.simulation.BatchEvaluator;
import io.pokerbaby.simulation.BatchOptions;
import io.pokerbaby.simulation.ExperienceSink;
import io.pokerbaby.simulation.HandStepper;
import io.pokerbaby.simulation.SimulationRunner;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/** Standalone Java 21 example using only the installed simulation distribution. */
public final class BatchExample implements BatchEvaluator {
    private static final AgentDescriptor MODEL = new AgentDescriptor("uniform-demo-v1",
            ModelAdapter.OBSERVATION_VERSION, ModelAdapter.ACTION_VERSION,
            Optional.empty(), Optional.empty(), Optional.empty());
    private static final SinglePositionEvaluator LOCAL = SinglePositionEvaluator.uniform(MODEL);

    @Override public boolean supports(AgentDescriptor descriptor) {
        return MODEL.equals(descriptor);
    }

    @Override public List<Reply> evaluate(List<HandStepper.Evaluation> requests) {
        return requests.reversed().stream()
                .map(row -> new Reply(row.requestId(), LOCAL.evaluate(row.input())))
                .toList();
    }

    public static void main(String[] args) {
        var registry = AgentRegistry.standard();
        registry.register(new AgentFactory.Model(MODEL, () -> LOCAL));
        var batch = new BatchOptions(new BatchExample(), 16, 8, 5, 5000);
        var sink = ExperienceSink.ndjson();
        Path directory = Path.of(args[0]);
        var result = SimulationRunner.run(Path.of("examples/simulation/batch.json"), directory, registry, batch, sink);
        System.out.println(result);
        SimulationRunner.reproduce(directory, 0, System.out, registry, batch);
    }
}
