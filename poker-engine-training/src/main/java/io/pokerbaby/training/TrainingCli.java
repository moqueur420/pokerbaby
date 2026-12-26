package io.pokerbaby.training;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static java.nio.charset.StandardCharsets.UTF_8;

/** File-based bridge for one frozen iteration of training. */
public final class TrainingCli {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .build();

    private TrainingCli() {}

    private record Limits(int threads, int blockSize, int maxTables, int batchSize,
                          long collectMillis, long timeoutMillis) {}
    private record Series(String seriesId, String config, String directory) {}
    private record Model(String agentId, String modelVersion, String modelSha256, String file) {}
    private record Probe(float[] x, float[] logits, float value) {}
    private record Job(String experimentId, int iteration, Limits simulation, List<Model> models, List<Series> series) {}

    /**
     * Checks the native runtime or executes the series listed in a Python-generated job.
     * @param args doctor, run JOB or resume JOB
     * @throws IOException if a job, model or probe cannot be read
     */
    public static void main(String[] args) throws IOException {
        if (Runtime.version().feature() != 21) throw new IllegalStateException("Training requires JDK 21");
        if (args.length == 1 && args[0].equals("doctor")) {
            try (var revision = TrainingCli.class.getResourceAsStream("/pokerbaby-revision.txt")) {
                System.out.println(JSON.writeValueAsString(Map.of(
                        "jdk", System.getProperty("java.runtime.version"),
                        "vendor", System.getProperty("java.vendor"),
                        "revision", revision == null ? "unknown" : new String(revision.readAllBytes(), UTF_8).strip(),
                        "onnxRuntime", OnnxPolicy.runtimeVersion(),
                        "jackson", JSON.version().toString(),
                        "observationVersion", ModelAdapter.HU_FEATURES_VERSION,
                        "actionVersion", ModelAdapter.POT_GRID_VERSION,
                        "experienceVersion", ExperienceSink.ppo().schemaVersion())));
            }
        } else if (args.length == 2 && (args[0].equals("run") || args[0].equals("resume"))) {
            var file = Path.of(args[1]).toAbsolutePath().normalize();
            run(file.getParent(), JSON.readValue(file.toFile(), Job.class), args[0].equals("resume"));
        } else {
            throw new IllegalArgumentException("Expected doctor, run JOB or resume JOB");
        }
    }

    private static Path resolve(Path root, String file) {
        var path = root.resolve(file).normalize();
        if (!path.startsWith(root) || path.equals(root)) throw new IllegalArgumentException("Invalid job path");
        return path;
    }

    private static void run(Path root, Job job, boolean resume) throws IOException {
        try (var models = new Policies()) {
            for (var model : job.models) models.load(model, resolve(root, model.file));
            var limits = job.simulation;
            var options = new BatchOptions(models, limits.maxTables, limits.batchSize, limits.collectMillis,
                    limits.timeoutMillis);
            for (var series : job.series) {
                try {
                    var config = resolve(root, series.config);
                    var output = resolve(root, series.directory);
                    var manifest = output.resolve("manifest.json");
                    if (resume && Files.isRegularFile(manifest)) {
                        var saved = JSON.readTree(manifest.toFile());
                        if (!saved.path("config").equals(JSON.readTree(config.toFile()))) {
                            throw new IllegalArgumentException("Series configuration differs from manifest");
                        }
                        if (!saved.path("status").asText().equals("COMPLETED")) {
                            SimulationRunner.resume(output, limits.threads, models.registry, options, ExperienceSink.ppo());
                        }
                    } else {
                        SimulationRunner.run(config, output, models.registry, options, ExperienceSink.ppo());
                    }
                } catch (IOException | RuntimeException error) {
                    throw new IOException("Series " + series.seriesId + ": " + error.getMessage(), error);
                }
            }
        }
    }

    private static final class Policies implements BatchEvaluator, AutoCloseable {
        private final AgentRegistry registry = AgentRegistry.standard();
        private final Map<AgentDescriptor, OnnxPolicy> policies = new HashMap<>();

        void load(Model model, Path file) throws IOException {
            var descriptor = new AgentDescriptor(model.agentId, ModelAdapter.HU_FEATURES_VERSION,
                    ModelAdapter.POT_GRID_VERSION, Optional.of(model.modelVersion),
                    Optional.of(model.modelSha256), Optional.empty());
            if (policies.containsKey(descriptor)) throw new IllegalArgumentException("Duplicate model");
            var policy = new OnnxPolicy(descriptor, Files.readAllBytes(file));
            policies.put(descriptor, policy);
            var probes = JSON.readValue(file.resolveSibling("probes.json").toFile(), Probe[].class);
            if (probes.length == 0) throw new IllegalArgumentException("Missing PyTorch probes");
            for (var probe : probes) policy.verify(probe.x, probe.logits, probe.value);
            registry.register(new AgentFactory.Model(descriptor, () -> policy));
        }

        @Override public boolean supports(AgentDescriptor descriptor) {
            return policies.containsKey(descriptor);
        }

        @Override public List<Reply> evaluate(List<HandStepper.Evaluation> requests) {
            var policy = policies.get(requests.getFirst().input().descriptor());
            return requests.stream().map(row -> new Reply(row.requestId(), policy.evaluate(row.input()))).toList();
        }

        @Override public void close() {
            policies.values().forEach(OnnxPolicy::close);
        }
    }
}
