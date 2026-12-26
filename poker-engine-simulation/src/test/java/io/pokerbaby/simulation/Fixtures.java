package io.pokerbaby.simulation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

final class Fixtures {
    private Fixtures() {}

    static byte[] resource(String path) throws IOException {
        try (var input = Objects.requireNonNull(Fixtures.class.getResourceAsStream("/" + path))) {
            return input.readAllBytes();
        }
    }

    static String fixture(String path) throws IOException {
        return new String(resource(path), StandardCharsets.UTF_8);
    }

    static String settings(String name, Map<String, ?> overrides) throws IOException {
        var fields = Json.parse(resource("config/" + name + ".json"));
        fields.putAll(overrides);
        return Json.encode(fields);
    }

    static RunConfig config(String json) {
        return RunConfig.parse(Json.parse(json.getBytes(StandardCharsets.UTF_8)));
    }
}
