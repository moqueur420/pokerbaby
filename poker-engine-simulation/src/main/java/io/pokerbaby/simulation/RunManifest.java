package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentRegistry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Run identity is fixed before creating a player. Timing never enters deterministic output. */
final class RunManifest {
    private final Path directory;
    private final String revision;
    private final String configSha256;
    private final long startNanos = System.nanoTime();
    private final Map<String, Object> fields = new LinkedHashMap<>();

    RunManifest(Path directory, RunConfig config, AgentRegistry registry) throws IOException {
        this(directory, config, registry, null, null);
    }

    RunManifest(Path directory, RunConfig config, AgentRegistry registry, BatchOptions batch,
                ExperienceSink.Factory experience) throws IOException {
        this.directory = directory;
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
        fields.put("batch", batch == null ? Map.of("mode", "none") : batch.fields());
        fields.put("revision", revision);
        fields.put("jdk", System.getProperty("java.runtime.version"));
        fields.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version")
                + " " + System.getProperty("os.arch"));
        fields.put("startedAt", Instant.now().toString());
        fields.put("threads", config.threads());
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
        fields.put("status", status);
        if (!status.equals("RUNNING")) {
            fields.put("finishedAt", Instant.now().toString());
            fields.put("durationMillis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
        }
        RunFiles.write(directory.resolve("manifest.json"), RunFiles.json(fields));
    }

    void checkpoint(long nextBlock, Summary totals, Map<String, Object> lastBlock) throws IOException {
        var checkpoint = new LinkedHashMap<String, Object>();
        checkpoint.put("checkpointVersion", 1);
        checkpoint.put("runId", fields.get("runId"));
        checkpoint.put("revision", revision);
        checkpoint.put("protocol", fields.get("protocol"));
        checkpoint.put("configSha256", configSha256);
        checkpoint.put("agentA", fields.get("agentA"));
        checkpoint.put("agentB", fields.get("agentB"));
        checkpoint.put("experience", fields.get("experience"));
        checkpoint.put("nextBlock", nextBlock);
        checkpoint.put("summary", totals.fields());
        checkpoint.put("lastBlock", lastBlock);
        RunFiles.write(directory.resolve("checkpoint.json"), RunFiles.json(checkpoint));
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

    static RunConfig read(Path directory, AgentRegistry registry) throws IOException {
        try {
            var fields = Json.parse(Files.readAllBytes(directory.resolve("manifest.json")));
            if (!"PB1".equals(fields.get("protocol"))) throw new IllegalArgumentException("protocol");
            var config = RunConfig.parse(Json.fields(fields.get("config"), "config"));
            config.validateAgents(registry);
            checkAgent(fields, "agentA", registry.require(config.agentA()).descriptor());
            checkAgent(fields, "agentB", registry.require(config.agentB()).descriptor());
            return config;
        } catch (IllegalArgumentException ex) {
            throw new SimulationException(5, "Incompatible manifest: " + ex.getMessage(), ex);
        }
    }

    private static void checkAgent(Map<String, Object> fields, String key, AgentDescriptor descriptor) {
        var saved = Json.fields(fields.get(key), key);
        var current = describe(descriptor);
        for (String name : current.keySet()) {
            if (!Objects.equals(current.get(name), saved.get(name))) {
                throw new IllegalArgumentException(key + "." + name);
            }
        }
        for (String name : saved.keySet()) {
            if (!current.containsKey(name)) throw new IllegalArgumentException(key + "." + name);
        }
    }
}
