package io.pokerbaby.engine.json;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.HandEvent;
import io.pokerbaby.engine.HandHistory;
import io.pokerbaby.engine.HandReplayer;
import io.pokerbaby.engine.ReplayException;
import io.pokerbaby.engine.ReplayResult;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Objects;

import static io.pokerbaby.engine.json.HistoryFormatException.Code.INCOMPLETE_HAND;
import static io.pokerbaby.engine.json.HistoryFormatException.Code.INVALID_HISTORY;

/**
 * Portable single-hand JSON, schema version 1. Methods are thread-safe.
 * Null arguments throw {@link NullPointerException}.
 */
public final class HandHistoryJson {
    private static final JsonFactory JSON = new JsonFactory();

    private HandHistoryJson() {
    }

    /**
     * Reads one document, including an empty history or a valid decision point.
     * @param bytes UTF-8 document
     * @return the replay-checked history
     * @throws HistoryFormatException on invalid input
     */
    public static HandHistory read(byte[] bytes) {
        return read(bytes, false);
    }

    /**
     * Requires all payouts. An unknown showdown hand may prevent independent
     * verification of the winner even when the hand is complete.
     * @param bytes UTF-8 document
     * @return the completed history
     * @throws HistoryFormatException on invalid or incomplete input
     */
    public static HandHistory readCompleted(byte[] bytes) {
        return read(bytes, true);
    }

    private static HandHistory read(byte[] bytes, boolean completed) {
        Objects.requireNonNull(bytes, "bytes");
        HandHistory history = HistoryReader.read(JsonValue.parse(JSON, bytes));
        ReplayResult replay = validate(history);
        if (completed && !replay.lastSnapshot().isComplete()) {
            throw new HistoryFormatException(INCOMPLETE_HAND, "$.events", "Expected a completed hand");
        }
        return history;
    }

    private static ReplayResult validate(HandHistory history) {
        try {
            return HandReplayer.replay(history);
        } catch (ReplayException error) {
            String path = "$.events[" + (error.eventNumber() - 1) + "]";
            throw new HistoryFormatException(INVALID_HISTORY, path, error.getMessage(), -1, error);
        }
    }

    /**
     * Validates the original history before removing the opponent's private deal.
     * Public showdown events are retained.
     * @param history source history
     * @param seat viewer's seat, 0 or 1
     * @return canonical UTF-8 for the checked player history
     * @throws IllegalArgumentException on an invalid seat
     * @throws HistoryFormatException if either history fails replay
     */
    public static byte[] writeForPlayer(HandHistory history, int seat) {
        Objects.requireNonNull(history, "history");
        if (seat != 0 && seat != 1) throw new IllegalArgumentException("Expected seat 0 or 1");
        validate(history);
        return write(history.forPlayer(seat));
    }

    /**
     * Checks and writes one history in canonical schema order.
     * @param history source history, including any private cards it contains
     * @return compact UTF-8 without a BOM or final newline
     * @throws HistoryFormatException if the history fails replay
     */
    public static byte[] write(HandHistory history) {
        validate(Objects.requireNonNull(history, "history"));
        var out = new ByteArrayOutputStream(1024);
        try (JsonGenerator json = JSON.createGenerator(out)) {
            var header = history.header();
            var meta = header.meta();
            json.writeStartObject();
            json.writeNumberField("schemaVersion", header.schemaVersion());
            json.writeStringField("handId", meta.handId());
            if (meta.startedAt().isPresent()) {
                json.writeStringField("startedAt", meta.startedAt().orElseThrow().toString());
            }
            json.writeNumberField("smallBlind", header.config().smallBlind());
            json.writeNumberField("bigBlind", header.config().bigBlind());
            json.writeNumberField("buttonSeat", header.buttonSeat());
            json.writeArrayFieldStart("players");
            for (int seat = 0; seat < 2; seat++) {
                json.writeStartObject();
                json.writeNumberField("seat", seat);
                json.writeStringField("id", meta.playerId(seat));
                json.writeNumberField("stack", header.startingStacks().get(seat));
                json.writeEndObject();
            }
            json.writeEndArray();
            json.writeArrayFieldStart("events");
            for (HandEvent event : history.events()) writeEvent(json, event);
            json.writeEndArray();
            json.writeEndObject();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return out.toByteArray();
    }

    private static void writeEvent(JsonGenerator json, HandEvent event) throws IOException {
        json.writeStartObject();
        json.writeStringField("type", event.type());
        switch (event) {
            case HandEvent.PostBlind blind -> chips(json, blind.seat(), blind.amount());
            case HandEvent.DealHole hole -> {
                json.writeNumberField("seat", hole.seat());
                cards(json, hole.cards());
            }
            case HandEvent.ActionTaken taken -> {
                json.writeNumberField("seat", taken.seat());
                json.writeStringField("action", taken.action().type().name());
                if (taken.action().to().isPresent()) json.writeNumberField("to", taken.action().to().getAsLong());
            }
            case HandEvent.DealBoard board -> {
                json.writeStringField("street", board.street().name());
                cards(json, board.cards());
            }
            case HandEvent.ReturnUncalled refund -> chips(json, refund.seat(), refund.amount());
            case HandEvent.Showdown shown -> {
                json.writeNumberField("seat", shown.seat());
                cards(json, shown.cards());
                json.writeStringField("category", shown.category().name());
            }
            case HandEvent.Payout payout -> chips(json, payout.seat(), payout.amount());
        }
        json.writeEndObject();
    }

    private static void chips(JsonGenerator json, int seat, long amount) throws IOException {
        json.writeNumberField("seat", seat);
        json.writeNumberField("amount", amount);
    }

    private static void cards(JsonGenerator json, List<Card> cards) throws IOException {
        json.writeArrayFieldStart("cards");
        for (Card card : cards) json.writeString(card.toString());
        json.writeEndArray();
    }
}
