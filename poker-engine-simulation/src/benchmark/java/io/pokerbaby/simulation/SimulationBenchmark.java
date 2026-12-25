package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.SinglePositionEvaluator;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** One warmup and one measured run in the same JVM, outside the installed application. */
public final class SimulationBenchmark {
    private static final long WARMUP = 100_000;
    private static final int TABLES = 32;
    private static final MemoryMXBean MEMORY = ManagementFactory.getMemoryMXBean();
    private static final Path TEMPLATE = Path.of("examples/p0/config/load.json");
    private final Path output;
    private final long units;
    private final int threads;
    private final String history;
    private final int batchSize;
    private final boolean collect;
    private final boolean model;
    private final AtomicLong peak = new AtomicLong();
    private long started;
    private long gcStart;
    private long gcCountStart;
    private long committedBytes;
    private long countedBlocks;

    private SimulationBenchmark(String[] args) {
        output = Path.of(args[0]);
        units = Long.parseLong(args[1]);
        threads = Integer.parseInt(args[2]);
        history = args[3];
        batchSize = Integer.parseInt(args[4]);
        model = batchSize >= 0;
        collect = Boolean.parseBoolean(args[5]);
    }

    public static void main(String[] args) throws IOException {
        new SimulationBenchmark(args).run();
    }

    private Path config(Path target, long count) throws IOException {
        if (count == 10_000_000) {
            if (threads != 4 || !history.equals("none") || model || collect) throw new IllegalArgumentException();
            return TEMPLATE;
        }
        var values = Json.parse(Files.readAllBytes(TEMPLATE));
        values.put("units", count);
        values.put("threads", threads);
        values.put("history", history);
        if (history.equals("sample")) values.put("sampleEvery", 100);
        if (model) {
            values.put("agentA", Policy.MODEL.agentId());
            values.put("agentB", Policy.MODEL.agentId());
        }
        return Files.write(target, RunFiles.json(values));
    }

    private void run() throws IOException {
        var registry = AgentRegistry.standard();
        if (model) registry.register(new AgentFactory.Model(Policy.MODEL, () -> Policy.LOCAL));
        var policy = new Policy();
        var batch = batchSize > 0 ? new BatchOptions(policy, TABLES, batchSize, 5, 10_000) : null;
        var sink = collect ? ExperienceSink.ndjson() : null;
        Path input = config(output.resolve("config.json"), units);
        var warm = SimulationRunner.run(config(output.resolve("warmup.json"), WARMUP),
                output.resolve("warmup"), registry, batch, sink);
        if (warm.hands() != WARMUP) throw new IllegalStateException("Warmup incomplete");
        policy.histogram.clear();
        System.gc();
        var measured = output.resolve("run");
        var sampler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().factory());
        try {
            sampler.scheduleAtFixedRate(this::sample, 0, 10, TimeUnit.MILLISECONDS);
            gcStart = gcMillis();
            gcCountStart = collections();
            long startUptime = ManagementFactory.getRuntimeMXBean().getUptime();
            started = System.nanoTime();
            var result = SimulationRunner.runObserved(input, measured, registry, batch, sink,
                    units == 10_000_000 ? this::progress : null);
            long elapsed = System.nanoTime() - started;
            long endUptime = ManagementFactory.getRuntimeMXBean().getUptime();
            var fields = metrics(result.hands(), elapsed);
            if (result.hands() != units || result.units() != units) throw new IllegalStateException("Hand count");
            fields.put("elapsedNanos", elapsed);
            fields.put("startUptimeMillis", startUptime);
            fields.put("endUptimeMillis", endUptime);
            fields.put("java", System.getProperty("java.runtime.version"));
            fields.put("os", System.getProperty("os.name"));
            fields.put("processors", Runtime.getRuntime().availableProcessors());
            fields.put("threads", threads);
            fields.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
            fields.put("history", history);
            fields.put("warmupHands", warm.hands());
            fields.put("decisions", result.decisions());
            fields.put("decisionsPerSecond", result.decisions() * 1.0e9 / elapsed);
            fields.put("handsPerSecond", result.hands() * 1.0e9 / elapsed);
            fields.put("resultsSha256", result.resultsSha256());
            if (model) {
                if (batch == null) policy.histogram.put("1", result.decisions());
                long rows = policy.histogram.entrySet().stream()
                        .mapToLong(entry -> Long.parseLong(entry.getKey()) * entry.getValue()).sum();
                if (rows != result.decisions()) throw new IllegalStateException("Missing batch positions");
                fields.put("batchSize", batchSize);
                fields.put("activeTables", batch == null ? threads : Math.min(TABLES, threads * batchSize));
                fields.put("batchHistogram", policy.histogram);
                fields.put("experience", collect);
            }
            Files.write(output.resolve("measurement.json"), RunFiles.json(fields));
            System.out.println(Json.encode(fields));
        } finally {
            sampler.shutdownNow();
        }
    }

    private long sample() {
        long used = MEMORY.getHeapMemoryUsage().getUsed();
        peak.accumulateAndGet(used, Math::max);
        return used;
    }

    private static long gcMillis() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(bean -> Math.max(0, bean.getCollectionTime())).sum();
    }

    private static long collections() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(bean -> Math.max(0, bean.getCollectionCount())).sum();
    }

    private Map<String, Object> metrics(long completed, long elapsed) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("hands", completed);
        fields.put("elapsedMillis", TimeUnit.NANOSECONDS.toMillis(elapsed));
        fields.put("heapBytes", sample());
        fields.put("peakHeapBytes", peak.get());
        fields.put("gcMillis", gcMillis() - gcStart);
        fields.put("collections", collections() - gcCountStart);
        return fields;
    }

    private void progress(long completed) throws IOException {
        if (completed % 100_000 != 0) return;
        Path run = output.resolve("run");
        long next = Json.number(Json.parse(Files.readAllBytes(run.resolve("checkpoint.json"))), "nextBlock");
        if (next * 10_000 != completed) throw new IllegalStateException("Noncontiguous progress");
        while (countedBlocks < next) {
            var dir = run.resolve("blocks/" + countedBlocks++);
            for (String file : List.of("summary.json", "block.json", "hashes.bin")) {
                committedBytes += Files.size(dir.resolve(file));
            }
        }
        var row = metrics(completed, System.nanoTime() - started);
        row.put("uptimeMillis", ManagementFactory.getRuntimeMXBean().getUptime());
        row.put("nextBlock", next);
        row.put("committedBytes", committedBytes + Files.size(run.resolve("checkpoint.json"))
                + Files.size(run.resolve("manifest.json")));
        System.out.println(Json.encode(row));
    }

    private static final class Policy implements BatchEvaluator {
        static final AgentDescriptor MODEL = new AgentDescriptor("uniform-load-v1",
                ModelAdapter.OBSERVATION_VERSION, ModelAdapter.ACTION_VERSION,
                Optional.empty(), Optional.empty(), Optional.empty());
        static final SinglePositionEvaluator LOCAL = SinglePositionEvaluator.uniform(MODEL);
        final Map<String, Long> histogram = new TreeMap<>();

        @Override public boolean supports(AgentDescriptor descriptor) {
            return MODEL.equals(descriptor);
        }

        @Override public List<Reply> evaluate(List<HandStepper.Evaluation> requests) {
            histogram.merge(Integer.toString(requests.size()), 1L, Long::sum);
            return requests.reversed().stream()
                    .map(request -> new Reply(request.requestId(), LOCAL.evaluate(request.input()))).toList();
        }
    }
}
