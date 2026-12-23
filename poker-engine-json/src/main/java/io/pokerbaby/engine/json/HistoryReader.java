package io.pokerbaby.engine.json;

import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.ActionType;
import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandCategory;
import io.pokerbaby.engine.HandEvent;
import io.pokerbaby.engine.HandHistory;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.SeatChips;
import io.pokerbaby.engine.Street;

import java.math.BigInteger;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static io.pokerbaby.engine.json.HistoryFormatException.Code.UNKNOWN_EVENT;
import static io.pokerbaby.engine.json.HistoryFormatException.Code.UNSUPPORTED_VERSION;

/** Schema checks and mapping. Betting, card visibility and settlement belong to replay. */
final class HistoryReader {
    private HistoryReader() {
    }

    static HandHistory read(JsonValue root) {
        JsonValue version = root.require("schemaVersion");
        if (!version.integer().equals(BigInteger.valueOf(HandHistory.SCHEMA_VERSION))) {
            throw new HistoryFormatException(UNSUPPORTED_VERSION, version.path(), "Expected schema version 1");
        }
        root.only("schemaVersion", "handId", "startedAt", "smallBlind", "bigBlind", "buttonSeat", "players", "events");
        String handId = identifier(root.require("handId"));
        Optional<Instant> startedAt = Optional.ofNullable(root.fields().get("startedAt")).map(HistoryReader::instant);
        long small = root.require("smallBlind").integer(1, SeatChips.MAX_INITIAL_STACK);
        long big = root.require("bigBlind").integer(small, SeatChips.MAX_INITIAL_STACK);
        int button = (int) root.require("buttonSeat").integer(0, 1);

        JsonValue players = root.require("players");
        if (players.array().size() != 2) throw players.invalid("Expected two players");
        Player first = player(players.array().get(0), 0);
        Player second = player(players.array().get(1), 1);
        if (first.id.equals(second.id)) {
            throw players.array().get(1).require("id").invalid("Player identifiers must differ");
        }
        if (second.stack > SeatChips.MAX_TOTAL - first.stack) {
            throw players.array().get(1).require("stack").invalid("Total stacks exceed the chip limit");
        }

        var meta = new HandMeta(handId, List.of(first.id, second.id), startedAt);
        var header = new HandHistory.Header(HandHistory.SCHEMA_VERSION, new GameConfig(small, big),
                meta, SeatChips.of(first.stack, second.stack), button);
        List<HandEvent> events = new ArrayList<>();
        for (JsonValue value : root.require("events").array()) events.add(event(value));
        return new HandHistory(header, events);
    }

    private record Player(String id, long stack) { }

    private static Player player(JsonValue value, int expectedSeat) {
        value.only("seat", "id", "stack");
        value.require("seat").integer(expectedSeat, expectedSeat);
        return new Player(identifier(value.require("id")), value.require("stack").integer(1, SeatChips.MAX_TOTAL));
    }

    private static String identifier(JsonValue value) {
        String id = value.string();
        if (id.isBlank()) throw value.invalid("Expected a non-blank identifier");
        return id;
    }

    private static Instant instant(JsonValue value) {
        try {
            return Instant.parse(value.string());
        } catch (DateTimeParseException error) {
            throw value.invalid("Invalid start time", error);
        }
    }

    private static HandEvent event(JsonValue value) {
        JsonValue type = value.require("type");
        return switch (type.string()) {
            case "post_blind" -> {
                value.only("type", "seat", "amount");
                yield new HandEvent.PostBlind(seat(value), amount(value));
            }
            case "deal_hole" -> {
                value.only("type", "seat", "cards");
                yield new HandEvent.DealHole(seat(value), cards(value, 2));
            }
            case "action" -> {
                value.only("type", "seat", "action", "to");
                yield new HandEvent.ActionTaken(seat(value), action(value));
            }
            case "deal_board" -> {
                value.only("type", "street", "cards");
                Street street = value.require("street").enumValue(Street.class);
                int count = switch (street) {
                    case FLOP -> 3;
                    case TURN, RIVER -> 1;
                    default -> throw value.require("street").invalid("Expected FLOP, TURN or RIVER");
                };
                yield new HandEvent.DealBoard(street, cards(value, count));
            }
            case "return_uncalled" -> {
                value.only("type", "seat", "amount");
                yield new HandEvent.ReturnUncalled(seat(value), amount(value));
            }
            case "showdown" -> {
                value.only("type", "seat", "cards", "category");
                yield new HandEvent.Showdown(seat(value), cards(value, 2),
                        value.require("category").enumValue(HandCategory.class));
            }
            case "payout" -> {
                value.only("type", "seat", "amount");
                yield new HandEvent.Payout(seat(value), amount(value));
            }
            default -> throw new HistoryFormatException(UNKNOWN_EVENT, type.path(), "Unknown event type");
        };
    }

    private static int seat(JsonValue event) {
        return (int) event.require("seat").integer(0, 1);
    }

    private static long amount(JsonValue event) {
        return event.require("amount").integer(1, SeatChips.MAX_TOTAL);
    }

    private static Action action(JsonValue event) {
        ActionType type = event.require("action").enumValue(ActionType.class);
        if (type == ActionType.BET || type == ActionType.RAISE) {
            return new Action(type, OptionalLong.of(event.require("to").integer(1, SeatChips.MAX_TOTAL)));
        }
        if (event.fields().containsKey("to")) throw event.require("to").invalid("Only BET and RAISE have a size");
        return new Action(type, OptionalLong.empty());
    }

    private static List<Card> cards(JsonValue event, int count) {
        JsonValue cards = event.require("cards");
        if (cards.array().size() != count) throw cards.invalid("Expected " + count + " cards");
        List<Card> result = new ArrayList<>(count);
        for (JsonValue item : cards.array()) {
            String name = item.string();
            Card card;
            try {
                card = Card.parse(name);
            } catch (IllegalArgumentException error) {
                throw item.invalid("Invalid card", error);
            }
            if (!card.toString().equals(name)) throw item.invalid("Non-canonical card");
            if (result.contains(card)) throw item.invalid("Repeated card");
            result.add(card);
        }
        return result;
    }
}
