package io.pokerbaby.engine.json;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.pokerbaby.engine.json.HistoryFormatException.Code.*;

/**
 * One document's tokens. Keep integer spellings and distinguish JSON null from
 * a missing field. Finish the syntax pass before applying any schema rules.
 */
record JsonValue(String path, JsonToken token, String text,
                 Map<String, JsonValue> fields, List<JsonValue> elements) {

    static JsonValue parse(JsonFactory factory, byte[] bytes) {
        return new Parser().parseDocument(factory, bytes);
    }

    private static String child(String parent, String key) {
        if (key.indexOf('.') < 0 && key.indexOf('[') < 0 && !key.isEmpty()) return parent + "." + key;
        return parent + "['" + key.replace("\\", "\\\\").replace("'", "\\'") + "']";
    }

    private static final class Parser {
        private String position = "$";

        private JsonValue parseDocument(JsonFactory factory, byte[] bytes) {
            // Jackson's byte parser also accepts UTF-16/32. Decode strictly and
            // retain the valid prefix to locate a malformed byte within a field.
            ByteBuffer input = ByteBuffer.wrap(bytes);
            CharBuffer chars = CharBuffer.allocate(bytes.length);
            var result = StandardCharsets.UTF_8.newDecoder().decode(input, chars, true);
            try (JsonParser parser = factory.createParser(chars.array(), 0, chars.position())) {
                if (parser.nextToken() == null) throw new IOException("Expected one JSON document");
                JsonValue value = readValue(parser, "$");
                position = "$";
                if (parser.nextToken() != null) {
                    throw new HistoryFormatException(INVALID_JSON, "$", "Trailing JSON value",
                            byteOffset(chars, parser.currentTokenLocation().getCharOffset()), null);
                }
                if (result.isError()) result.throwException();
                return value;
            } catch (IOException error) {
                if (result.isError()) {
                    try {
                        result.throwException();
                    } catch (CharacterCodingException encoding) {
                        throw new HistoryFormatException(INVALID_JSON, position, "Invalid UTF-8",
                                input.position(), encoding);
                    }
                }
                long offset = error instanceof JsonProcessingException syntax && syntax.getLocation() != null
                        ? byteOffset(chars, syntax.getLocation().getCharOffset()) : input.position();
                throw new HistoryFormatException(INVALID_JSON, position, "Malformed JSON", offset, error);
            }
        }

        private static long byteOffset(CharBuffer chars, long offset) {
            if (offset < 0) return -1;
            int count = (int) Math.min(chars.position(), offset);
            return new String(chars.array(), 0, count).getBytes(StandardCharsets.UTF_8).length;
        }

        private JsonValue readValue(JsonParser parser, String path) throws IOException {
            position = path;
            JsonToken token = parser.currentToken();
            if (token == JsonToken.START_OBJECT) {
                Map<String, JsonValue> fields = new LinkedHashMap<>();
                while (true) {
                    position = path;
                    // Jackson may start decoding the value while advancing to its key.
                    JsonToken next;
                    try {
                        next = parser.nextToken();
                    } catch (IOException failure) {
                        String key = parser.currentName();
                        if (key != null && !fields.containsKey(key)) position = child(path, key);
                        throw failure;
                    }
                    if (next == JsonToken.END_OBJECT) break;
                    String key = parser.currentName();
                    position = child(path, key);
                    if (fields.containsKey(key)) {
                        throw new HistoryFormatException(DUPLICATE_FIELD, position, "Repeated key");
                    }
                    parser.nextToken();
                    fields.put(key, readValue(parser, position));
                }
                return new JsonValue(path, token, null, fields, List.of());
            }
            if (token == JsonToken.START_ARRAY) {
                List<JsonValue> values = new ArrayList<>();
                while (true) {
                    position = path + "[" + values.size() + "]";
                    if (parser.nextToken() == JsonToken.END_ARRAY) break;
                    values.add(readValue(parser, position));
                }
                return new JsonValue(path, token, null, Map.of(), values);
            }
            return new JsonValue(path, token, parser.getText(), Map.of(), List.of());
        }
    }

    JsonValue require(String key) {
        if (token != JsonToken.START_OBJECT) throw invalid("Expected an object");
        JsonValue value = fields.get(key);
        if (value == null) throw new HistoryFormatException(MISSING_FIELD, child(path, key), "Required field");
        return value;
    }

    void only(String... keys) {
        if (token != JsonToken.START_OBJECT) throw invalid("Expected an object");
        List<String> allowed = List.of(keys);
        for (var entry : fields.entrySet()) {
            if (!allowed.contains(entry.getKey())) {
                throw new HistoryFormatException(UNKNOWN_FIELD, entry.getValue().path, "Unexpected field");
            }
        }
    }

    List<JsonValue> array() {
        if (token != JsonToken.START_ARRAY) throw invalid("Expected an array");
        return elements;
    }

    String string() {
        if (token != JsonToken.VALUE_STRING) throw invalid("Expected a string");
        return text;
    }

    BigInteger integer() {
        if (token != JsonToken.VALUE_NUMBER_INT) throw invalid("Expected an integer");
        return new BigInteger(text);
    }

    long integer(long min, long max) {
        BigInteger number = integer();
        if (number.compareTo(BigInteger.valueOf(min)) < 0 || number.compareTo(BigInteger.valueOf(max)) > 0) {
            throw invalid("Expected an integer in [" + min + ", " + max + "]");
        }
        return number.longValueExact();
    }

    <T extends Enum<T>> T enumValue(Class<T> type) {
        String name = string();
        try {
            return Enum.valueOf(type, name);
        } catch (IllegalArgumentException error) {
            throw invalid("Invalid " + type.getSimpleName(), error);
        }
    }

    HistoryFormatException invalid(String reason) {
        return invalid(reason, null);
    }

    HistoryFormatException invalid(String reason, Throwable cause) {
        return new HistoryFormatException(INVALID_VALUE, path, reason, -1, cause);
    }
}
