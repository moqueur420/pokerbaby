package io.pokerbaby.web;

import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandEvent;
import io.pokerbaby.engine.HandReplayer;
import io.pokerbaby.engine.HandSnapshot;
import io.pokerbaby.engine.HandState;
import io.pokerbaby.engine.LegalActions;
import io.pokerbaby.engine.MatchState;
import io.pokerbaby.engine.PlayerView;
import io.pokerbaby.engine.ReplayResult;
import io.pokerbaby.engine.ReplayStep;
import io.pokerbaby.engine.SeatChips;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.random.RandomGenerator;

final class GameSession {
    private final RandomGenerator decks;
    private final RandomGenerator bot;
    private MatchState match;
    private HandState hand;
    private MatchState matchAtStart;
    private Deck originalDeck;
    private final Map<Long, SavedHand> savedHands = new LinkedHashMap<>();
    private long handNumber;
    private long version;
    private CachedReplay cached;
    private int replayComputations;

    private record ReplayKey(String matchId, String handId, long version, int viewer) {}
    private record CachedReplay(ReplayKey key, ReplayResult replay, Map<String, Object> response) {}

    synchronized int replayComputations() {
        return replayComputations;
    }

    GameSession(RandomGenerator decks, RandomGenerator bot) {
        this.decks = decks;
        this.bot = bot;
        reset();
    }

    synchronized Map<String, Object> state() {
        // Project exclusively from PlayerView: never serialize the full HandState.
        PlayerView view = hand.viewFor(0);
        LegalActions legal = view.legalActions();
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("matchId", match.matchId());
        state.put("handId", hand.history().header().meta().handId());
        state.put("version", version);
        state.put("handNumber", handNumber);
        state.put("street", view.street().name());
        state.put("buttonSeat", view.buttonSeat());
        state.put("board", cards(view.board()));
        state.put("holeCards", cards(view.holeCards()));
        state.put("opponentCards", view.opponentCards().map(GameSession::cards).orElse(List.of()));
        state.put("stacks", List.of(view.stacks().get(0), view.stacks().get(1)));
        state.put("streetBets", List.of(view.streetBets().get(0), view.streetBets().get(1)));
        state.put("pot", view.pot());
        state.put("smallBlind", view.config().smallBlind());
        state.put("bigBlind", view.config().bigBlind());
        state.put("complete", view.isComplete());
        state.put("matchOver", match.isOver());
        state.put("hands", savedHands.entrySet().stream().map(entry -> Map.of(
                "handNumber", entry.getKey(), "complete", entry.getValue().hand().isComplete())).toList());
        state.put("legal", Map.of("fold", legal.canFold(), "check", legal.canCheck(),
                "callAmount", legal.callAmount(), "bet", range(legal.bet().orElse(null)),
                "raise", range(legal.raise().orElse(null))));
        state.put("history", view.history().events().stream().map(GameSession::event).toList());
        state.put("result", stateResult(view));
        return state;
    }

    private void verifyMatch(String matchId) {
        if (matchId == null || matchId.isBlank()) throw new IllegalArgumentException("matchId");
        if (!match.matchId().equals(matchId)) {
            throw new TableConflict("MATCH_CHANGED", "Матч изменился. Выберите ход заново.");
        }
    }

    synchronized Map<String, Object> replay(String matchId, long number) {
        verifyMatch(matchId);
        SavedHand saved = savedHand(number);
        return cachedReplay(saved, number).response();
    }

    private CachedReplay cachedReplay(SavedHand saved, long number) {
        HandState target = saved.hand();
        var key = new ReplayKey(match.matchId(), target.meta().handId(), version, 0);
        if (cached == null || !cached.key().equals(key)) {
            ReplayResult replay = HandReplayer.replay(target.history());
            replayComputations++;
            cached = new CachedReplay(key, replay, replayResponse(key.matchId(), number, version, target, replay));
        }
        return cached;
    }

    static Map<String, Object> replayResponse(String matchId, long number, long version,
                                               HandState hand, ReplayResult replay) {
        return Map.of("matchId", matchId, "handId", hand.meta().handId(),
                "version", version, "handNumber", number, "outcomeVerified", replay.outcomeVerified(),
                "events", hand.history().events().stream().map(GameSession::visibleEvent).toList(),
                "steps", replay.steps().stream().map(step -> replayStep(hand, number, step)).toList());
    }

    private static Map<String, Object> visibleEvent(HandEvent item) {
        return item instanceof HandEvent.DealHole hole && hole.seat() == 1
                ? Map.of("type", "deal_hidden", "seat", 1) : event(item);
    }

    private static Map<String, Object> replayStep(HandState hand, long number, ReplayStep step) {
        // Redact each historical prefix independently; never backfill future reveals.
        HandSnapshot snapshot = step.snapshot().forPlayer(0);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("handNumber", number);
        view.put("street", snapshot.street().name());
        view.put("buttonSeat", snapshot.history().header().buttonSeat());
        view.put("board", cards(snapshot.board()));
        view.put("holeCards", cards(snapshot.holeCards().get(0)));
        view.put("opponentCards", cards(snapshot.holeCards().get(1)));
        view.put("stacks", snapshot.stacks().values());
        view.put("streetBets", snapshot.streetBets().values());
        view.put("pot", snapshot.pot());
        view.put("smallBlind", snapshot.history().header().config().smallBlind());
        view.put("bigBlind", snapshot.history().header().config().bigBlind());
        view.put("complete", snapshot.isComplete());
        view.put("actingSeat", snapshot.actingSeat().orElse(-1));
        view.put("decisionPoint", snapshot.decisionPoint());
        view.put("legal", Map.of("fold", false, "check", false, "callAmount", 0, "bet", Map.of(), "raise", Map.of()));
        view.put("result", snapshot.isComplete() ? stateResult(hand.viewFor(0)) : null);
        return Map.of("number", step.eventNumber(), "prefixEnd", step.eventNumber(),
                "state", java.util.Collections.unmodifiableMap(view),
                "canResume", snapshot.decisionPoint() && snapshot.actingSeat().orElse(-1) == 0
                        && step.snapshot().holeCards().stream().allMatch(handCards -> handCards.size() == 2));
    }

    private static Object stateResult(PlayerView view) {
        return view.result().map(result -> Map.<String, Object>of(
                "winnerSeat", result.winnerSeat().orElse(-1), "pot", result.pot(),
                "showdown", result.wasShowdown(),
                "categories", result.ranks().stream().map(rank -> rank.category().name()).toList(),
                "net", view.stacks().get(0) - view.history().header().startingStacks().get(0))).orElse(null);
    }

    private static String required(Map<String, String> fields, String name) {
        String value = fields.get(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name);
        return value;
    }

    private static void verifyHand(HandState target, String id) {
        if (!target.history().header().meta().handId().equals(id)) {
            throw new TableConflict("HAND_CHANGED", "Раздача изменилась. Выберите ход заново.");
        }
    }

    synchronized Map<String, Object> command(String command, Map<String, String> fields) {
        String matchId = required(fields, "matchId");
        String handId = required(fields, "handId");
        long expected = Long.parseLong(required(fields, "version"));
        if (expected < 0) throw new IllegalArgumentException("version");
        verifyMatch(matchId);
        if (expected != version) {
            throw new TableConflict("STALE_VERSION", "Стол изменился. Выберите ход заново.");
        }
        if (!command.equals("resume")) verifyHand(hand, handId);
        switch (command) {
            case "new" -> reset();
            case "next" -> {
                if (!hand.isComplete() || match.isOver()) {
                    throw new TableConflict("STATE_CONFLICT", "Следующая раздача пока недоступна.");
                }
                startHand();
            }
            case "action" -> {
                if (hand.isComplete()) {
                    throw new TableConflict("STATE_CONFLICT", "Раздача уже завершена.");
                }
                String type = required(fields, "type");
                if (fields.containsKey("to") != (type.equals("BET") || type.equals("RAISE"))) {
                    throw new IllegalArgumentException("Unexpected bet amount");
                }
                Action action = switch (type) {
                    case "FOLD" -> Action.fold();
                    case "CHECK" -> Action.check();
                    case "CALL" -> Action.call();
                    case "BET" -> Action.betTo(amount(fields));
                    case "RAISE" -> Action.raiseTo(amount(fields));
                    default -> throw new IllegalArgumentException("Неизвестное действие.");
                };
                hand = HandEngine.apply(hand, 0, action);
                playBot();
            }
            case "resume" -> resume(fields, handId);
            default -> throw new IllegalArgumentException("Неизвестная команда.");
        }
        version++;
        cached = null;
        remember();
        return state();
    }

    private void resume(Map<String, String> fields, String handId) {
        long number = Long.parseLong(fields.getOrDefault("hand", ""));
        int index = Integer.parseInt(fields.getOrDefault("step", ""));
        SavedHand saved = savedHand(number);
        verifyHand(saved.hand(), handId);
        ReplayResult replay = cachedReplay(saved, number).replay();
        if (index < 0 || index >= replay.steps().size()) {
            throw new IllegalArgumentException("Такого шага нет.");
        }
        HandSnapshot snapshot = replay.steps().get(index).snapshot();
        if (!snapshot.decisionPoint() || snapshot.actingSeat().orElse(-1) != 0
                || snapshot.holeCards().stream().anyMatch(cards -> cards.size() != 2)) {
            throw new TableConflict("RESUME_UNAVAILABLE", "Продолжить можно только с точки вашего решения.");
        }
        Deck remaining = saved.originalDeck();
        for (int count = 0; count < 4 + snapshot.board().size(); count++) {
            remaining = remaining.draw().deck();
        }
        HandState restored = HandEngine.resume(snapshot, remaining);
        match = saved.matchAtStart();
        matchAtStart = saved.matchAtStart();
        originalDeck = saved.originalDeck();
        handNumber = number;
        hand = restored;
        savedHands.keySet().removeIf(key -> key >= number);
    }

    private SavedHand savedHand(long number) {
        if (number < 1) throw new IllegalArgumentException("hand");
        SavedHand saved = savedHands.get(number);
        if (saved == null) {
            throw new TableConflict("HAND_UNAVAILABLE", "Раздача больше не доступна. Обновите список.");
        }
        return saved;
    }

    private void remember() {
        savedHands.put(handNumber, new SavedHand(matchAtStart, originalDeck, hand));
        while (savedHands.size() > 20) {
            savedHands.remove(savedHands.keySet().iterator().next());
        }
    }

    private void reset() {
        savedHands.clear();
        match = MatchState.start(UUID.randomUUID().toString(), List.of("human", "bot"),
                GameConfig.DEFAULT, SeatChips.of(10_000, 10_000), 0);
        startHand();
    }

    private void startHand() {
        handNumber = match.handNumber();
        matchAtStart = match;
        originalDeck = Deck.shuffled(decks);
        hand = match.nextHand(originalDeck);
        playBot();
        remember();
    }

    private void playBot() {
        while (!hand.isComplete() && hand.actingSeat().orElseThrow() == 1) {
            hand = HandEngine.apply(hand, 1, chooseBotAction(hand.viewFor(1), bot));
        }
        if (hand.isComplete()) {
            match = match.afterHand(hand.result().orElseThrow());
        }
    }

    // A deliberately modest opponent. Its only game information is its own view.
    private static Action chooseBotAction(PlayerView view, RandomGenerator random) {
        LegalActions legal = view.legalActions();
        double roll = random.nextDouble();
        if (legal.canCall() && legal.canFold()
                && legal.callAmount() > view.config().bigBlind() * 3 && roll < 0.18) {
            return Action.fold();
        }
        if (legal.canRaise() && roll > 0.88) {
            return Action.raiseTo(legal.raise().orElseThrow().minTo());
        }
        if (legal.canBet() && roll > 0.58) {
            LegalActions.BetRange range = legal.bet().orElseThrow();
            return Action.betTo(Math.min(range.maxTo(), Math.max(range.minTo(), view.pot() / 2)));
        }
        return legal.canCheck() ? Action.check() : Action.call();
    }

    private static long amount(Map<String, String> fields) {
        try {
            return Long.parseLong(fields.getOrDefault("to", ""));
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("Укажите целое число фишек.");
        }
    }

    private static List<String> cards(List<Card> cards) {
        return cards.stream().map(Card::toString).toList();
    }

    private static Map<String, Long> range(LegalActions.BetRange range) {
        return range == null ? Map.of() : Map.of("min", range.minTo(), "max", range.maxTo());
    }

    private static Map<String, Object> event(HandEvent event) {
        return switch (event) {
            case HandEvent.PostBlind blind -> Map.of("type", blind.type(), "seat", blind.seat(), "amount", blind.amount());
            case HandEvent.DealHole hole -> Map.of("type", hole.type(), "seat", hole.seat(), "cards", cards(hole.cards()));
            case HandEvent.ActionTaken taken -> Map.of("type", taken.type(), "seat", taken.seat(),
                    "action", taken.action().type().name(), "to", taken.action().to().orElse(0));
            case HandEvent.DealBoard board -> Map.of("type", board.type(), "street", board.street().name(), "cards", cards(board.cards()));
            case HandEvent.ReturnUncalled returned -> Map.of("type", returned.type(), "seat", returned.seat(), "amount", returned.amount());
            case HandEvent.Showdown shown -> Map.of("type", shown.type(), "seat", shown.seat(),
                    "cards", cards(shown.cards()), "category", shown.category().name());
            case HandEvent.Payout payout -> Map.of("type", payout.type(), "seat", payout.seat(), "amount", payout.amount());
        };
    }

    private record SavedHand(MatchState matchAtStart, Deck originalDeck, HandState hand) {
    }
}
