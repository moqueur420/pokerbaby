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
import io.pokerbaby.simulation.SimulationException;
import io.pokerbaby.simulation.SimulationRunner;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static java.nio.charset.StandardCharsets.UTF_8;

/** File-based bridge for one frozen iteration of training. */
public final class TrainingCli {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    private TrainingCli() {}

    private record Limits(int threads, int blockSize, int maxTables, int batchSize,
                          long collectMillis, long timeoutMillis) {}
    private record Series(String seriesId, String config, String directory, String agentA, String agentB,
                          String seed, long units, List<String> trainable) {}
    private record Model(String agentId, String modelVersion, String modelSha256, String file) {}
    private record Job(String experimentId, int iteration, String purpose, Limits simulation,
                       List<Model> models, List<Series> series) {}

    /**
     * Checks the native runtime or executes the series listed in a Python-generated job.
     * @param args doctor, verify/ranges MODEL GENERATION SHA256, run JOB or resume JOB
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
        } else if (args.length == 4 && (args[0].equals("verify") || args[0].equals("ranges"))) {
            try (var models = new Policies()) {
                var file = Path.of(args[1]);
                var loaded = models.load(new Model(args[2], args[2], args[3], args[1]), file);
                if (args[0].equals("ranges")) {
                    int count = PolicyProbes.verifySuits(loaded.policy, loaded.adapter, loaded.probes);
                    System.out.println(JSON.writeValueAsString(Map.of("suitChecks", count,
                            "spots", RangeProbes.measure(loaded.policy, loaded.adapter))));
                }
            }
        } else if (args.length == 2 && (args[0].equals("run") || args[0].equals("resume"))) {
            var file = Path.of(args[1]).toAbsolutePath().normalize();
            run(file.getParent(), JSON.readValue(file.toFile(), Job.class), args[0].equals("resume"));
            long heap = ManagementFactory.getMemoryPoolMXBeans().stream()
                    .filter(pool -> pool.getType() == MemoryType.HEAP)
                    .mapToLong(pool -> pool.getPeakUsage().getUsed()).sum();
            System.out.println(JSON.writeValueAsString(Map.of("heapPoolPeakBytes", heap)));
        } else {
            throw new IllegalArgumentException("Expected doctor, verify/ranges MODEL GENERATION SHA256, run JOB or resume JOB");
        }
    }

    private static Path resolve(Path root, String file) {
        var path = root.resolve(file).normalize();
        if (!path.startsWith(root) || path.equals(root)) throw new IllegalArgumentException("Invalid job path");
        return path;
    }

    private static void run(Path root, Job job, boolean resume) throws IOException {
        if (job.experimentId.isBlank() || job.iteration < 0
                || !(job.purpose.equals("training") || job.purpose.equals("selection"))) {
            throw new IllegalArgumentException("Invalid experiment, iteration or purpose");
        }
        var ids = new HashSet<String>();
        var directories = new HashSet<Path>();
        for (var series : job.series) {
            if (!ids.add(series.seriesId) || !directories.add(resolve(root, series.directory))) {
                throw new IllegalArgumentException("Duplicate series or directory: " + series.seriesId);
            }
            List<String> players = List.of();
            if (job.purpose.equals("training") && series.agentA.equals("G" + job.iteration)) {
                players = series.agentA.equals(series.agentB) ? List.of("A", "B") : List.of("A");
            }
            if (!players.equals(series.trainable)) {
                throw new IllegalArgumentException("Series " + series.seriesId + ": incompatible training roles");
            }
        }
        try (var models = new Policies()) {
            for (var model : job.models) models.load(model, resolve(root, model.file));
            var limits = job.simulation;
            var options = new BatchOptions(models, limits.maxTables, limits.batchSize, limits.collectMillis,
                    limits.timeoutMillis);
            for (var series : job.series) {
                try {
                    var config = resolve(root, series.config);
                    var fields = JSON.readTree(config.toFile());
                    if (!series.agentA.equals(fields.path("agentA").asText())
                            || !series.agentB.equals(fields.path("agentB").asText())
                            || !series.seed.equals(fields.path("seed").asText())
                            || series.units != fields.path("units").asLong()
                            || limits.threads != fields.path("threads").asInt()
                            || limits.blockSize != fields.path("blockSize").asInt()) {
                        throw new IllegalArgumentException("Series participants, seed or limits differ from plan");
                    }
                    var ppo = ExperienceSink.ppo();
                    var sink = new ExperienceSink.Factory(ppo.schemaVersion(), Map.of(
                            "experimentId", job.experimentId, "iteration", Integer.toString(job.iteration),
                            "seriesId", series.seriesId, "purpose", job.purpose), ppo.opener());
                    var output = resolve(root, series.directory);
                    var manifest = output.resolve("manifest.json");
                    if (resume && Files.isRegularFile(manifest)) {
                        var saved = JSON.readTree(manifest.toFile());
                        if (!saved.path("config").equals(fields)
                                || !saved.path("experience").path("parameters").equals(JSON.valueToTree(sink.parameters()))) {
                            throw new IllegalArgumentException("Series configuration differs from manifest");
                        }
                        if (!saved.path("status").asText().equals("COMPLETED")) {
                            SimulationRunner.resume(output, limits.threads, models.registry, options, sink);
                        }
                    } else {
                        SimulationRunner.run(config, output, models.registry, options, sink);
                    }
                } catch (IOException | RuntimeException error) {
                    var reason = error instanceof SimulationException failure ? failure.description() : error.getMessage();
                    throw new IOException("Series " + series.seriesId + ": " + reason, error);
                }
            }
        }
    }

    private record LoadedPolicy(OnnxPolicy policy, ModelAdapter adapter, PolicyProbes[] probes) {}

    private static final class Policies implements BatchEvaluator, AutoCloseable {
        private final AgentRegistry registry = AgentRegistry.standard();
        private final Map<AgentDescriptor, OnnxPolicy> policies = new HashMap<>();

        LoadedPolicy load(Model model, Path file) throws IOException {
            if (!model.agentId.equals(model.modelVersion)) {
                throw new IllegalArgumentException("Incompatible model version for " + model.agentId);
            }
            var descriptor = new AgentDescriptor(model.agentId, ModelAdapter.HU_FEATURES_VERSION,
                    ModelAdapter.POT_GRID_VERSION, Optional.of(model.modelVersion),
                    Optional.of(model.modelSha256), Optional.empty());
            if (policies.containsKey(descriptor)) throw new IllegalArgumentException("Duplicate model");
            var policy = new OnnxPolicy(descriptor, Files.readAllBytes(file));
            policies.put(descriptor, policy);
            var probes = JSON.readValue(file.resolveSibling("probes.json").toFile(), PolicyProbes[].class);
            var adapter = new ModelAdapter(descriptor);
            PolicyProbes.verify(policy, adapter, probes);
            registry.register(new AgentFactory.Model(descriptor, () -> policy));
            return new LoadedPolicy(policy, adapter, probes);
        }

        @Override public boolean supports(AgentDescriptor descriptor) {
            return policies.containsKey(descriptor);
        }

        @Override public List<Reply> evaluate(List<HandStepper.Evaluation> requests) {
            var policy = policies.get(requests.getFirst().input().descriptor());
            var outputs = policy.evaluateBatch(requests.stream().map(HandStepper.Evaluation::input).toList());
            return IntStream.range(0, requests.size())
                    .mapToObj(i -> new Reply(requests.get(i).requestId(), outputs.get(i))).toList();
        }

        @Override public void close() {
            policies.values().forEach(OnnxPolicy::close);
        }
    }
}
