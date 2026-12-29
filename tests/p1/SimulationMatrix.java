import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.onnx.OnnxPolicy;
import io.pokerbaby.simulation.BatchEvaluator;
import io.pokerbaby.simulation.BatchOptions;
import io.pokerbaby.simulation.ExperienceSink;
import io.pokerbaby.simulation.HandStepper;
import io.pokerbaby.simulation.SimulationRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/** Source-launched from test_smoke.py with the installed training distribution and a real G0. */
public class SimulationMatrix {
    public static void main(String[] args) throws Exception {
        var root = Path.of(args[0]);
        var descriptor = new AgentDescriptor("G0", ModelAdapter.HU_FEATURES_VERSION, ModelAdapter.POT_GRID_VERSION,
                Optional.of("G0"), Optional.of(args[2]), Optional.empty());
        var full = new AtomicBoolean();
        var partial = new AtomicBoolean();
        try (var policy = new OnnxPolicy(descriptor, Files.readAllBytes(Path.of(args[1])))) {
            var registry = AgentRegistry.standard();
            registry.register(new AgentFactory.Model(descriptor, () -> policy));
            for (int threads : List.of(1, 4)) {
                var config = root.resolve("config-" + threads + ".json");
                SimulationRunner.run(config, root.resolve("local-" + threads), registry, null, ExperienceSink.ppo());
                for (int size : List.of(1, 8)) {
                    for (boolean reverse : List.of(false, true)) {
                        var evaluator = new BatchEvaluator() {
                            @Override public boolean supports(AgentDescriptor id) {
                                return descriptor.equals(id);
                            }

                            @Override public List<Reply> evaluate(List<HandStepper.Evaluation> requests) {
                                var outputs = policy.evaluateBatch(requests.stream()
                                        .map(HandStepper.Evaluation::input).toList());
                                if (size == 8 && outputs.size() == 8) full.set(true);
                                if (size == 8 && outputs.size() < 8) partial.set(true);
                                var replies = new ArrayList<Reply>();
                                for (int i = 0; i < outputs.size(); i++) {
                                    replies.add(new Reply(requests.get(i).requestId(), outputs.get(i)));
                                }
                                return reverse ? replies.reversed() : replies;
                            }
                        };
                        var options = new BatchOptions(evaluator, 16, size, 5, 5000);
                        var out = root.resolve("batch-" + threads + "-" + size + "-" + reverse);
                        SimulationRunner.run(config, out, registry, options, ExperienceSink.ppo());
                        if (threads == 4 && size == 8 && reverse) {
                            SimulationRunner.run(config, root.resolve("disabled"), registry, options);
                            SimulationRunner.run(config, root.resolve("legacy"), registry, options, ExperienceSink.ndjson());
                        }
                    }
                }
            }
        }
        if (!full.get() || !partial.get()) throw new AssertionError("Expected complete and partial batches");
    }
}
