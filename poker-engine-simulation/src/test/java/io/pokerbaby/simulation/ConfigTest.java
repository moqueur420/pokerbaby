package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static io.pokerbaby.simulation.Fixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class ConfigTest {
    @TempDir Path temp;

    @ParameterizedTest
    @ValueSource(strings = {"pairs", "pairs-parallel", "sample", "match", "load"})
    void allExampleConfigsRoundTrip(String name) throws IOException {
        var config = config(fixture("config/" + name + ".json"));
        config.validateAgents(AgentRegistry.standard());
        assertEquals(config, config(Json.encode(config.fields())));
    }

    @Test
    void fieldTypesRangesAndConditionalKeys() throws IOException {
        for (String field : Json.parse(resource("config/pairs.json")).keySet()) {
            var fields = Json.parse(resource("config/pairs.json"));
            fields.remove(field);
            invalid(Json.encode(fields), field);
        }
        reject("configVersion", 0, 2, "1");
        reject("protocol", "pb1", "PB2", 1);
        reject("mode", "PAIR", "team");
        reject("history", "every");
        reject("units", -1, 0, "4", BigInteger.ONE.shiftLeft(63));
        reject("threads", 0, 257, 4294967297L);
        reject("blockSize", 0, 100001);
        reject("stacks", List.of(), List.of(1), List.of(1, 2), List.of(0, 0), List.of(1, "1"),
                List.of(1, 2, 3), List.of(1000000000001L, 1000000000001L));
        reject("buttonSeat", -1, 2);
        reject("smallBlind", 0, 101);
        reject("bigBlind", 49, 1000000000001L);
        reject("seed", 42, "", "00", "-0", "+1", " 42", "1 ", "01", "-01", "1e2",
                "9223372036854775808", "-9223372036854775809");
        reject("sampleEvery", 0, 1);
        reject("maxHandsPerMatch", 0, 1);
        reject("extension", "ignored");
        var pairs = fixture("config/pairs.json");
        invalid(pairs.replace("\"all\"", "\"sample\""), "sampleEvery");
        invalid(pairs.replace("\"paired\"", "\"match\""), "maxHandsPerMatch");
        invalid(fixture("config/sample.json").replace("\"sampleEvery\": 3", "\"sampleEvery\": 0"), "sampleEvery");
        invalid(fixture("config/match.json").replace("\"maxHandsPerMatch\": 1000", "\"maxHandsPerMatch\": -1"), "maxHandsPerMatch");
    }

    @Test
    void strictUtf8JsonAndNoCoercion() throws IOException {
        String pairs = fixture("config/pairs.json");
        invalid(pairs.replace("\"units\":", "\"units\":1,\"units\":"), "units");
        invalid(pairs.replace("\"units\": 8", "\"units\": 8.0"), "units");
        invalid(pairs.replace("\"units\": 8", "\"units\": 8e0"), "units");
        invalid(pairs.replace("\"seed\": \"42\"", "\"seed\": null"), "seed");
        invalid(pairs.replace("\"units\": 8", "\"units\": true"), "units");
        for (String broken : List.of("", "[]", "false", "{", pairs + "{}", "{/*bad*/}")) {
            assertThrows(IllegalArgumentException.class, () -> config(broken));
        }
        assertThrows(IllegalArgumentException.class, () -> Json.parse(pairs.getBytes(StandardCharsets.UTF_16LE)));
        assertThrows(IllegalArgumentException.class, () -> Json.parse(new byte[]{(byte) 0xff}));
    }

    @Test
    void limitsAndOverflowAreCheckedBeforeCreatingPlayers() throws IOException {
        var fields = Json.parse(resource("config/pairs.json"));
        fields.put("threads", 256);
        fields.put("blockSize", 100000);
        fields.put("stacks", List.of(1000000000000L, 1000000000000L));
        fields.put("agentA", "custom");
        fields.put("agentB", "custom");
        var registry = new AgentRegistry();
        registry.register(new AgentFactory.Direct(AgentDescriptor.standard("custom"), () -> fail("No factory calls")));
        var file = temp.resolve("config.json");
        long maxPairs = Long.MAX_VALUE / 200_000;
        for (long seed : new long[]{Long.MIN_VALUE, 0, Long.MAX_VALUE}) {
            fields.put("seed", Long.toString(seed));
            fields.put("units", maxPairs);
            Files.writeString(file, Json.encode(fields));
            assertEquals(seed, RunConfig.load(file, registry).seed());
        }
        for (long units : new long[]{maxPairs + 1, Long.MAX_VALUE}) {
            fields.put("units", units);
            Files.writeString(file, Json.encode(fields));
            var failure = assertThrows(SimulationException.class, () -> RunConfig.load(file, registry));
            assertEquals(2, failure.code());
            assertTrue(failure.getMessage().contains("units"));
        }
        fields.put("units", 2);
        fields.put("mode", "match");
        fields.put("maxHandsPerMatch", Long.MAX_VALUE);
        invalid(Json.encode(fields), "maxHandsPerMatch");
    }

    @Test
    void registryErrorsAndFileErrorsAreDistinct() throws IOException {
        var file = temp.resolve("config.json");
        assertEquals(5, assertThrows(SimulationException.class,
                () -> RunConfig.load(file, AgentRegistry.standard())).code());
        for (String field : List.of("agentA", "agentB")) {
            var fields = Json.parse(resource("config/pairs.json"));
            fields.put(field, "unknown");
            Files.writeString(file, Json.encode(fields));
            var failure = assertThrows(SimulationException.class, () -> RunConfig.load(file, AgentRegistry.standard()));
            assertEquals(2, failure.code());
            assertTrue(failure.getMessage().contains(field));
        }
    }

    private static void reject(String key, Object... invalid) throws IOException {
        var fields = Json.parse(resource("config/pairs.json"));
        for (var value : invalid) {
            fields.put(key, value);
            invalid(Json.encode(fields), key);
        }
    }

    private static void invalid(String json, String key) {
        var error = assertThrows(IllegalArgumentException.class, () -> config(json), json);
        assertTrue(error.getMessage().contains(key), error::getMessage);
    }
}
