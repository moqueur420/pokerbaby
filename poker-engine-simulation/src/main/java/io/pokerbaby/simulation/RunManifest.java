package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentRegistry;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Run identity is fixed before creating a player. Timing never enters deterministic output. */
final class RunManifest {
    private final Path directory;
    private final RunConfig config;
    private final String revision;
    private final String configSha256;
    private final long startNanos = System.nanoTime();
    private final Map<String, Object> fields = new LinkedHashMap<>();
    private final List<Map<String, Object>> attempts = new ArrayList<>();
    private final Map<String, Object> attempt = new LinkedHashMap<>();

    RunManifest(Path directory, RunConfig config, AgentRegistry registry) throws IOException {
        this(directory, config, registry, null, null);
    }

    RunManifest(Path directory, RunConfig config, AgentRegistry registry, BatchOptions batch,
                ExperienceSink.Factory experience) throws IOException {
        this.directory = directory;
        this.config = config;
        try (var input = RunManifest.class.getResourceAsStream("/pokerbaby-revision.txt")) {
            revision = input == null ? "unknown" : new String(input.readAllBytes(), UTF_8).strip();
        }
        var identity = config.fields();
        identity.remove("threads");
        configSha256 = Block.hex(Pb1.sha256().digest(Json.encode(identity).getBytes(UTF_8)));
        fields.put("runId", UUID.randomUUID().toString());
        fields.put("config", config.fields());
        fields.put("protocol", "PB1");
        fields.put("agentA", describe(registry.require(config.agentA()).descriptor()));
        fields.put("agentB", describe(registry.require(config.agentB()).descriptor()));
        fields.put("experience", experience == null ? Map.of("mode", "none") : experience.fields());
        fields.put("revision", revision);
        attempt.put("batch", batch == null ? Map.of("mode", "none") : batch.fields());
        attempt.put("jdk", System.getProperty("java.runtime.version"));
        attempt.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version")
                + " " + System.getProperty("os.arch"));
        attempt.put("startedAt", Instant.now().toString());
        attempt.put("threads", config.threads());
        attempt.put("fromBlock", 0L);
        fields.put("attempts", attempts);
    }

    RunConfig config() {
        return config;
    }

    boolean collectsExperience() {
        return !"none".equals(Json.fields(fields.get("experience"), "experience").get("mode"));
    }

    static Map<String, Object> describe(AgentDescriptor agent) {
        var entry = new LinkedHashMap<String, Object>();
        entry.put("agentId", agent.agentId());
        entry.put("observationVersion", agent.observationVersion());
        entry.put("actionVersion", agent.actionVersion());
        agent.modelVersion().ifPresent(value -> entry.put("modelVersion", value));
        agent.modelSha256().ifPresent(value -> entry.put("modelSha256", value));
        agent.parametersSha256().ifPresent(value -> entry.put("parametersSha256", value));
        return entry;
    }

    void publish(String status) throws IOException {
        if (attempts.isEmpty() || attempts.getLast() != attempt) attempts.add(attempt);
        attempt.put("status", status);
        if (!status.equals("RUNNING")) {
            attempt.put("finishedAt", Instant.now().toString());
            attempt.put("durationMillis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
        }
        fields.putAll(attempt);
        RunFiles.write(directory.resolve("manifest.json"), RunFiles.json(fields));
    }

    private Map<String, Object> identity() {
        var identity = new LinkedHashMap<String, Object>();
        identity.put("checkpointVersion", 1);
        for (String key : List.of("runId", "revision", "protocol", "agentA", "agentB", "experience")) {
            identity.put(key, fields.get(key));
        }
        identity.put("configSha256", configSha256);
        return identity;
    }

    void checkpoint(long nextBlock, Summary totals, Map<String, Object> lastBlock) throws IOException {
        var checkpoint = identity();
        checkpoint.put("nextBlock", nextBlock);
        checkpoint.put("summary", totals.fields());
        checkpoint.put("lastBlock", lastBlock);
        RunFiles.write(directory.resolve("checkpoint.json"), RunFiles.json(checkpoint));
    }

    Checkpoint loadCheckpoint() throws IOException {
        try {
            var saved = Json.parse(RunFiles.read(directory.resolve("checkpoint.json")));
            if (Json.number(saved, "checkpointVersion") != 1) throw incompatible("checkpointVersion");
            var expected = identity();
            expected.remove("checkpointVersion");
            for (var entry : expected.entrySet()) {
                String name = entry.getKey();
                if (entry.getValue() instanceof Map<?, ?>) {
                    compare(saved, name, Json.fields(entry.getValue(), name));
                } else if (!Objects.equals(entry.getValue(), saved.get(name))) {
                    throw incompatible(name);
                }
            }
            var checkpoint = Checkpoint.parse(config, saved);
            if (!attempt.containsKey("status")) attempt.put("fromBlock", checkpoint.nextBlock());
            return checkpoint;
        } catch (IllegalArgumentException ex) {
            throw new SimulationException(5, "CHECKPOINT_CORRUPT: " + ex.getMessage(), ex);
        }
    }

    void failed(SimulationException error) {
        // Interrupted file channels would prevent writing the failure record.
        boolean interrupted = Thread.interrupted();
        try {
            try {
                RunFiles.write(directory.resolve("failure.json"), RunFiles.json(error.diagnostic(revision)));
            } catch (IOException | SimulationException secondary) {
                error.addSuppressed(secondary);
            }
            try {
                publish("FAILED");
            } catch (IOException | SimulationException secondary) {
                error.addSuppressed(secondary);
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    static RunManifest resume(Path directory, Integer threads, AgentRegistry registry, BatchOptions batch,
                              ExperienceSink.Factory experience) throws IOException {
        try {
            var saved = Json.parse(RunFiles.read(directory.resolve("manifest.json")));
            String status = Json.string(saved, "status");
            if (status.equals("COMPLETED")) throw new SimulationException(2, "COMPLETED run is read-only", null);
            if (!status.equals("FAILED") && !status.equals("RUNNING")) throw incompatible("status");
            var config = configuration(saved, registry);
            if (threads != null) config = config.withThreads(threads);
            var current = new RunManifest(directory, config, registry, batch, experience);
            if (!current.revision.equals(saved.get("revision")) || current.revision.equals("unknown")) {
                throw incompatible("revision");
            }
            compare(saved, "experience", Json.fields(current.fields.get("experience"), "experience"));
            current.fields.put("runId", UUID.fromString(Json.string(saved, "runId")).toString());
            if (!(saved.get("attempts") instanceof List<?> prior) || prior.isEmpty()) throw incompatible("attempts");
            for (Object item : prior) current.attempts.add(Json.fields(item, "attempt"));
            if (!status.equals(current.attempts.getLast().get("status"))) throw incompatible("attempt.status");
            if (status.equals("RUNNING")) current.attempts.getLast().put("status", "INTERRUPTED");
            return current;
        } catch (IllegalArgumentException ex) {
            throw new SimulationException(5, "Incompatible manifest: " + ex.getMessage(), ex);
        }
    }

    static RunConfig read(Path directory, AgentRegistry registry) throws IOException {
        try {
            return configuration(Json.parse(RunFiles.read(directory.resolve("manifest.json"))), registry);
        } catch (IllegalArgumentException ex) {
            throw new SimulationException(5, "Incompatible manifest: " + ex.getMessage(), ex);
        }
    }

    private static RunConfig configuration(Map<String, Object> fields, AgentRegistry registry) {
        if (!"PB1".equals(fields.get("protocol"))) throw incompatible("protocol");
        var config = RunConfig.parse(Json.fields(fields.get("config"), "config"));
        config.validateAgents(registry);
        compare(fields, "agentA", describe(registry.require(config.agentA()).descriptor()));
        compare(fields, "agentB", describe(registry.require(config.agentB()).descriptor()));
        return config;
    }

    private static void compare(Map<String, Object> fields, String key, Map<String, Object> current) {
        var saved = Json.fields(fields.get(key), key);
        for (String name : current.keySet()) {
            if (!Objects.equals(current.get(name), saved.get(name))) throw incompatible(key + "." + name);
        }
        for (String name : saved.keySet()) {
            if (!current.containsKey(name)) throw incompatible(key + "." + name);
        }
    }

    private static SimulationException incompatible(String field) {
        return new SimulationException(5, "Incompatible run: " + field, null);
    }
}
