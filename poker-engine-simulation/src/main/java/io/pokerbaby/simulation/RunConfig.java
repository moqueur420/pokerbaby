package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.SeatChips;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

record RunConfig(String mode, long units, long seed, String agentA, String agentB, SeatChips stacks,
                 int buttonSeat, GameConfig blinds, int threads, int blockSize,
                 String history, long sampleEvery, long maxHandsPerMatch) {
    static final int ACTION_LIMIT = 100_000;
    private static final List<String> REQUIRED = List.of("configVersion", "protocol", "mode", "units", "seed",
            "agentA", "agentB", "stacks", "buttonSeat", "smallBlind", "bigBlind", "threads", "blockSize", "history");

    RunConfig {
        if (!Set.of("independent", "paired", "match").contains(mode)) throw invalid("mode");
        if (!Set.of("none", "sample", "all").contains(history)) throw invalid("history");
        if (units <= 0) throw invalid("units");
        if (threads < 1 || threads > 256) throw invalid("threads");
        if (blockSize < 1 || blockSize > 100_000) throw invalid("blockSize");
        if (buttonSeat < 0 || buttonSeat > 1) throw invalid("buttonSeat");
        if (history.equals("sample") ? sampleEvery <= 0 : sampleEvery != 0) throw invalid("sampleEvery");
        if (mode.equals("match") ? maxHandsPerMatch <= 0 : maxHandsPerMatch != 0) throw invalid("maxHandsPerMatch");
        if (mode.equals("paired") && stacks.get(0) != stacks.get(1)) throw invalid("stacks");
        stacks.validateMatchStart();
        long perUnit = switch (mode) {
            case "match" -> maxHandsPerMatch;
            case "paired" -> 2;
            default -> 1;
        };
        try {
            Math.multiplyExact(Math.multiplyExact(units, perUnit), ACTION_LIMIT);
        } catch (ArithmeticException overflow) {
            throw invalid(mode.equals("match") ? "units * maxHandsPerMatch" : "units");
        }
    }

    static RunConfig load(Path file, AgentRegistry registry) {
        try {
            var config = parse(Json.parse(Files.readAllBytes(file)));
            config.validateAgents(registry);
            return config;
        } catch (IllegalArgumentException ex) {
            throw new SimulationException(2, ex.getMessage(), ex);
        } catch (IOException ex) {
            throw SimulationException.io(ex);
        }
    }

    static RunConfig parse(Map<String, Object> fields) {
        var keys = new ArrayList<>(REQUIRED);
        if ("match".equals(fields.get("mode"))) keys.add("maxHandsPerMatch");
        if ("sample".equals(fields.get("history"))) keys.add("sampleEvery");
        for (String key : fields.keySet()) if (!keys.contains(key)) throw invalid(key);
        for (String key : keys) if (!fields.containsKey(key)) throw invalid(key);
        if (Json.number(fields, "configVersion") != 1) throw invalid("configVersion");
        if (!"PB1".equals(Json.string(fields, "protocol"))) throw invalid("protocol");
        if (!(fields.get("stacks") instanceof List<?> s) || s.size() != 2) throw invalid("stacks");
        long first = Json.integer(s.get(0), "stacks[0]");
        long second = Json.integer(s.get(1), "stacks[1]");
        if (first < 1 || second < 1 || first > SeatChips.MAX_INITIAL_STACK || second > SeatChips.MAX_INITIAL_STACK) {
            throw invalid("stacks");
        }
        GameConfig game;
        try {
            game = new GameConfig(Json.number(fields, "smallBlind"), Json.number(fields, "bigBlind"));
        } catch (IllegalArgumentException ex) {
            throw invalid("smallBlind/bigBlind");
        }
        return new RunConfig(Json.string(fields, "mode"), Json.number(fields, "units"),
                decimal(Json.string(fields, "seed"), "seed"), Json.string(fields, "agentA"),
                Json.string(fields, "agentB"), SeatChips.of(first, second), smallInt(fields, "buttonSeat"),
                game, smallInt(fields, "threads"), smallInt(fields, "blockSize"), Json.string(fields, "history"),
                fields.containsKey("sampleEvery") ? Json.number(fields, "sampleEvery") : 0,
                fields.containsKey("maxHandsPerMatch") ? Json.number(fields, "maxHandsPerMatch") : 0);
    }

    static long decimal(String text, String field) {
        try {
            long value = Long.parseLong(text);
            if (Long.toString(value).equals(text)) return value;
        } catch (NumberFormatException ignored) {
            // Use one field-specific diagnostic for syntax and range errors.
        }
        throw invalid(field);
    }

    private static int smallInt(Map<String, Object> fields, String key) {
        long value = Json.number(fields, key);
        if (value != (int) value) throw invalid(key);
        return (int) value;
    }

    private static IllegalArgumentException invalid(String field) {
        return new IllegalArgumentException("Invalid or missing field: " + field);
    }

    void validateAgents(AgentRegistry registry) {
        registry.freeze();
        for (String field : List.of("agentA", "agentB")) {
            try {
                registry.require(field.equals("agentA") ? agentA : agentB);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(field + ": " + e.getMessage(), e);
            }
        }
    }

    RunConfig withThreads(int count) {
        return new RunConfig(mode, units, seed, agentA, agentB, stacks, buttonSeat, blinds, count, blockSize,
                history, sampleEvery, maxHandsPerMatch);
    }

    boolean export(long unit) {
        return history.equals("all") || history.equals("sample") && unit % sampleEvery == 0;
    }

    Map<String, Object> fields() {
        var values = new TreeMap<String, Object>();
        values.put("configVersion", 1);
        values.put("protocol", "PB1");
        values.put("mode", mode);
        values.put("units", units);
        values.put("seed", Long.toString(seed));
        values.put("agentA", agentA);
        values.put("agentB", agentB);
        values.put("stacks", stacks.values());
        values.put("buttonSeat", buttonSeat);
        values.put("smallBlind", blinds.smallBlind());
        values.put("bigBlind", blinds.bigBlind());
        values.put("threads", threads);
        values.put("blockSize", blockSize);
        values.put("history", history);
        if (sampleEvery > 0) values.put("sampleEvery", sampleEvery);
        if (maxHandsPerMatch > 0) values.put("maxHandsPerMatch", maxHandsPerMatch);
        return values;
    }
}
