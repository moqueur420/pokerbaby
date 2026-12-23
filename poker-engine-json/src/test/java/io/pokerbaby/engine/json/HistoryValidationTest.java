package io.pokerbaby.engine.json;

import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandHistory;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.SeatChips;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.CharacterCodingException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

import static io.pokerbaby.engine.json.HandHistoryJson.*;
import static io.pokerbaby.engine.json.HandHistoryJsonTest.fixture;
import static io.pokerbaby.engine.json.HistoryFormatException.Code.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class HistoryValidationTest {
    private static final String FOLD = new String(fixture("valid/fold.json"), UTF_8);
    private static final String SPEC = new String(fixture("valid/spec.json"), UTF_8);
    private static final String AUTO = new String(fixture("valid/automatic.json"), UTF_8);

    private static HistoryFormatException reject(String input, HistoryFormatException.Code code, String path) {
        var error = assertThrows(HistoryFormatException.class, () -> read(input.getBytes(UTF_8)));
        assertEquals(code, error.code(), error::getMessage);
        assertEquals(path, error.path(), error::getMessage);
        return error;
    }

    @Test
    @DisplayName("J-01, J-08: empty history, maximum hand supply and Java API arguments")
    void empty() {
        var h = HandHistory.empty(new GameConfig(1, SeatChips.MAX_INITIAL_STACK),
                new HandMeta("  h  ", List.of("A", "B")), SeatChips.of(SeatChips.MAX_TOTAL - 1, 1), 1);
        assertEquals(h, read(write(h)));
        assertEquals(INCOMPLETE_HAND, assertThrows(HistoryFormatException.class, () -> readCompleted(write(h))).code());
        assertThrows(NullPointerException.class, () -> read(null));
        assertThrows(NullPointerException.class, () -> readCompleted(null));
        assertThrows(NullPointerException.class, () -> write(null));
        assertThrows(NullPointerException.class, () -> writeForPlayer(null, 0));
        assertThrows(IllegalArgumentException.class, () -> writeForPlayer(h, -1));
        assertThrows(IllegalArgumentException.class, () -> writeForPlayer(h, 2));
    }

    @Test
    @DisplayName("J-02: arbitrary input key order, UTC, Cyrillic and JSON escaping")
    void canonicalOrder() {
        String input = """
                { "events": [], "buttonSeat": 1, "bigBlind": 10, "smallBlind": 10,
                  "startedAt": "2026-12-14T12:00:00+03:00", "handId": " матч ",
                  "players": [{"stack": 5, "id": "А\\\"Б", "seat": 0},
                              {"id": "В\\\\Г", "seat": 1, "stack": 15}], "schemaVersion": 1 }
                """;
        var h = read(input.getBytes(UTF_8));
        assertEquals(Optional.of(Instant.parse("2026-12-14T09:00:00Z")), h.header().meta().startedAt());
        assertEquals("А\"Б", h.header().meta().playerId(0));
        String canonical = """
                {"schemaVersion":1,"handId":" матч ","startedAt":"2026-12-14T09:00:00Z","smallBlind":10,"bigBlind":10,\
                "buttonSeat":1,"players":[{"seat":0,"id":"А\\\"Б","stack":5},{"seat":1,"id":"В\\\\Г","stack":15}],"events":[]}""";
        assertArrayEquals(canonical.getBytes(UTF_8), write(h));
        assertEquals(h, read(write(h)));
        String reordered = SPEC.replace("\"type\":\"action\",\"seat\":0,\"action\":\"RAISE\",\"to\":250",
                "\"to\":250,\"action\":\"RAISE\",\"seat\":0,\"type\":\"action\"");
        assertArrayEquals(SPEC.getBytes(UTF_8), write(readCompleted(reordered.getBytes(UTF_8))));
    }

    @Test
    @DisplayName("J-04: report the position of malformed UTF-8 after Cyrillic text")
    void malformedBytes() {
        byte[] bytes = AUTO.getBytes(UTF_8);
        int index = AUTO.substring(0, AUTO.indexOf("2s")).getBytes(UTF_8).length;
        bytes[index] = (byte) 0xc0;
        var error = assertThrows(HistoryFormatException.class, () -> read(bytes));
        assertEquals(INVALID_JSON, error.code());
        assertEquals("$.events[2].cards[0]", error.path());
        assertEquals(OptionalInt.of(3), error.eventNumber());
        assertEquals(index, error.byteOffset().orElseThrow());
        assertInstanceOf(CharacterCodingException.class, error.getCause());
        assertEquals(AUTO.getBytes(UTF_8).length, reject(AUTO + "{}", INVALID_JSON, "$").byteOffset().orElseThrow());
    }

    @Test
    @DisplayName("J-04, J-05: syntax and duplicate keys precede version, schema precedes game rules")
    void precedence() {
        reject("", INVALID_JSON, "$");
        reject("[]", INVALID_VALUE, "$");
        reject("{}", MISSING_FIELD, "$.schemaVersion");
        reject("{\"schemaVersion\":1,\"events[3]\":0}", UNKNOWN_FIELD, "$['events[3]']");
        reject("{\"schemaVersion\":2,\"events\":[{\"seat\":!}]}", INVALID_JSON, "$.events[0].seat");
        reject("{\"schemaVersion\":2,\"events\":[{\"seat\":0,\"seat\":1}]}", DUPLICATE_FIELD, "$.events[0].seat");
        reject("{\"handId\":null,\"schemaVersion\":2}", UNSUPPORTED_VERSION, "$.schemaVersion");
        reject(FOLD.replace("\"seat\":0,\"id\"", "\"seat\":0,\"se\\u0061t\":1,\"id\""),
                DUPLICATE_FIELD, "$.players[0].seat");
        reject(FOLD.replace("\"amount\":50", "\"amount\":51").replace("\"FOLD\"", "\"bad\""),
                INVALID_VALUE, "$.events[4].action");
        reject(FOLD.replace("\"type\":\"action\"", "\"type\":\"deal_hidden\""), UNKNOWN_EVENT, "$.events[4].type");
        reject(FOLD.replace("\"id\":\"A\"", "\"id\":\"A\",\"other\":0"), UNKNOWN_FIELD, "$.players[0].other");
        reject(FOLD.replace("\"action\":\"FOLD\"", "\"action\":\"FOLD\",\"value\":0"),
                UNKNOWN_FIELD, "$.events[4].value");
        reject(FOLD.replace("\"events\":", "\"outcomeVerified\":true,\"events\":"), UNKNOWN_FIELD, "$.outcomeVerified");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "1.5", "1e2", "true", "\"100\"", "null", "1000000000001", "18446744073709551716"})
    @DisplayName("J-06: integer representation and bounds before conversion")
    void numbers(String value) {
        reject(FOLD.replace("\"bigBlind\":100", "\"bigBlind\":" + value), INVALID_VALUE, "$.bigBlind");
    }

    @Test
    @DisplayName("J-06: header invariants")
    void header() {
        reject(FOLD.replace("\"buttonSeat\":0", "\"buttonSeat\":2"), INVALID_VALUE, "$.buttonSeat");
        reject(FOLD.replace("\"id\":\"B\"", "\"id\":\"A\""), INVALID_VALUE, "$.players[1].id");
        reject(FOLD.replace("\"stack\":10000", "\"stack\":1000000000001"), INVALID_VALUE, "$.players[1].stack");
        reject(FOLD.replace("\"seat\":1,\"id\"", "\"seat\":0,\"id\""), INVALID_VALUE, "$.players[1].seat");
        reject(FOLD.replace(",{\"seat\":1,\"id\":\"B\",\"stack\":10000}", ""), INVALID_VALUE, "$.players");
        reject(FOLD.replace("\"events\":[", "\"events\":[null,"), INVALID_VALUE, "$.events[0]");
        reject(FOLD.replace("{\"seat\":0,\"id\":\"A\",\"stack\":10000}", "null"),
                INVALID_VALUE, "$.players[0]");
        reject(AUTO.replace("2026-12-14T09:00:00Z", "yesterday"), INVALID_VALUE, "$.startedAt");
        reject(AUTO.replace("\"2026-12-14T09:00:00Z\"", "null"), INVALID_VALUE, "$.startedAt");
        reject(FOLD.replace("\"events\":", "\"events\":{},\"ignored\":"), UNKNOWN_FIELD, "$.ignored");
        reject(FOLD.substring(0, FOLD.indexOf("\"events\":")) + "\"events\":null}", INVALID_VALUE, "$.events");
    }

    @Test
    @DisplayName("J-06, J-07: cards, actions, categories and replay error boundaries")
    void events() {
        reject(SPEC.replace(",\"to\":250", ""), MISSING_FIELD, "$.events[4].to");
        reject(SPEC.replace("\"to\":300", "\"to\":0"), INVALID_VALUE, "$.events[8].to");
        reject(SPEC.replace("\"CALL\"", "\"CALL\",\"to\":null"), INVALID_VALUE, "$.events[5].to");
        reject(SPEC.replace("As", "as"), INVALID_VALUE, "$.events[2].cards[0]");
        reject(SPEC.replace("Kd", "As"), INVALID_VALUE, "$.events[2].cards[1]");
        reject(SPEC.replace("Qs", "As"), INVALID_HISTORY, "$.events[6]");
        reject(SPEC.replace("\"7d\",", ""), INVALID_VALUE, "$.events[6].cards");
        reject(SPEC.replace("FLOP", "PREFLOP"), INVALID_VALUE, "$.events[6].street");
        reject(AUTO.replace("ONE_PAIR", "UNKNOWN"), INVALID_VALUE, "$.events[8].category");
        reject(AUTO.replace("ONE_PAIR", "FULL_HOUSE"), INVALID_HISTORY, "$.events[8]");
        reject(AUTO.replace("\"cards\":[\"2s\",\"Jh\"],\"category\"", "\"cards\":[\"Jh\",\"2s\"],\"category\""),
                INVALID_HISTORY, "$.events[8]");
    }
}
