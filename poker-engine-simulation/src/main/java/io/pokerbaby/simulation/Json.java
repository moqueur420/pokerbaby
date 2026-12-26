package io.pokerbaby.simulation;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Strict integer-only configuration reader and compact JSON encoders. */
final class Json {
    private static final JsonFactory FACTORY = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    private Json() {}

    static Map<String, Object> parse(byte[] data) {
        try (JsonParser parser = FACTORY.createParser(StandardCharsets.UTF_8.newDecoder()
                .decode(ByteBuffer.wrap(data)).toString())) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw new IllegalArgumentException("Expected object");
            var root = object(parser, 0);
            if (parser.nextToken() != null) throw new IllegalArgumentException("Unexpected trailing JSON");
            return root;
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid JSON: " + e.getMessage(), e);
        }
    }

    private static Map<String, Object> object(JsonParser parser, int depth) throws IOException {
        var map = new LinkedHashMap<String, Object>();
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String key = parser.currentName();
            parser.nextToken();
            map.put(key, value(parser, depth + 1, key));
        }
        return map;
    }

    private static Object value(JsonParser parser, int depth, String key) throws IOException {
        if (depth > 12) throw new IllegalArgumentException(key + ": too deeply nested");
        return switch (parser.currentToken()) {
            case VALUE_STRING -> parser.getText();
            case VALUE_NULL -> null;
            case VALUE_NUMBER_INT -> parser.getBigIntegerValue();
            case START_OBJECT -> object(parser, depth);
            case START_ARRAY -> {
                List<Object> values = new ArrayList<>();
                while (parser.nextToken() != JsonToken.END_ARRAY) values.add(value(parser, depth + 1, key));
                yield values;
            }
            default -> throw new IllegalArgumentException(key + ": unexpected JSON type");
        };
    }

    static Map<String, Object> fields(Object value, String field) {
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException("Expected object: " + field);
        var result = new LinkedHashMap<String, Object>();
        map.forEach((key, item) -> result.put((String) key, item));
        return result;
    }

    static String string(Map<String, Object> map, String field) {
        if (map.get(field) instanceof String text) return text;
        throw new IllegalArgumentException("Expected string: " + field);
    }

    static long number(Map<String, Object> map, String field) {
        return integer(map.get(field), field);
    }

    static long integer(Object value, String field) {
        if (value instanceof BigInteger n && n.bitLength() <= 63) return n.longValueExact();
        throw new IllegalArgumentException("Expected signed 64-bit integer: " + field);
    }

    static byte[] recordBytes(String line) throws IOException {
        if (line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0) throw new IOException("Multiple lines");
        try (var parser = FACTORY.createParser(line)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw new IOException("Expected record object");
            parser.skipChildren();
            if (parser.nextToken() != null) throw new IOException("Multiple records");
        }
        return (line + "\n").getBytes(StandardCharsets.UTF_8);
    }

    static String encode(Object value) {
        var bytes = new ByteArrayOutputStream();
        try (var writer = FACTORY.createGenerator(bytes)) {
            write(writer, value);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static void write(JsonGenerator writer, Object value) throws IOException {
        switch (value) {
            case Map<?, ?> map -> {
                writer.writeStartObject();
                for (var entry : map.entrySet()) {
                    writer.writeFieldName((String) entry.getKey());
                    write(writer, entry.getValue());
                }
                writer.writeEndObject();
            }
            case List<?> items -> {
                writer.writeStartArray();
                for (var item : items) write(writer, item);
                writer.writeEndArray();
            }
            case float[] vector -> {
                writer.writeStartArray();
                for (float element : vector) writer.writeNumber(element);
                writer.writeEndArray();
            }
            case Boolean flag -> writer.writeBoolean(flag);
            case Double n -> writer.writeNumber(n);
            case Integer n -> writer.writeNumber(n);
            case Long n -> writer.writeNumber(n);
            case BigInteger n -> writer.writeNumber(n);
            case String text -> writer.writeString(text);
            case null -> writer.writeNull();
            default -> throw new IllegalArgumentException("Unsupported JSON value");
        }
    }
}
