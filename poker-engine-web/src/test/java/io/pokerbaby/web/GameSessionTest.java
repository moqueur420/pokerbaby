package io.pokerbaby.web;

import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.HandReplayer;
import io.pokerbaby.engine.SeatChips;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Random;

import io.pokerbaby.engine.IllegalActionException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNotSame;

class GameSessionTest {
    private final GameSession session = new GameSession(new Random(42), new Random(7));

    @Test
    void hidesTheOpponentsCardsInBothStateAndHistory() {
        Map<String, Object> state = session.state();
        assertEquals(List.of("2s", "Jh"), state.get("holeCards"));
        assertEquals(List.of(), state.get("opponentCards"));
        assertFalse(state.containsKey("deck"));
        long privateDeals = ((List<?>) state.get("history")).stream()
                .map(item -> (Map<?, ?>) item)
                .filter(event -> event.get("type").equals("deal_hole"))
                .peek(event -> assertEquals(0, event.get("seat")))
                .count();
        assertEquals(1, privateDeals);
    }

    @Test
    void foldSettlesTheHandAndNextHandTransfersStacksAndButton() {
        Map<String, Object> settled = command("action", Map.of("type", "FOLD"));
        assertEquals(true, settled.get("complete"));
        assertEquals(List.of(9_950L, 10_050L), settled.get("stacks"));
        assertEquals(List.of(), settled.get("opponentCards"));
        Map<String, Object> next = command("next", Map.of());
        assertEquals(2L, next.get("handNumber"));
        assertEquals(1, next.get("buttonSeat"));
        assertEquals(20_000L, totalChips(next));
    }

    @Test
    void illegalAndStaleActionsDoNotChangeTheState() {
        Map<String, Object> before = session.state();
        assertThrows(IllegalActionException.class, () -> command("action", Map.of("type", "CHECK")));
        assertEquals(before, session.state());
        assertThrows(IllegalActionException.class, () -> command("action", Map.of("type", "RAISE", "to", "199")));
        assertEquals(before, session.state());
        command("action", Map.of("type", "CALL"));
        Map<String, Object> after = session.state();
        assertThrows(IllegalStateException.class, () -> send(session, "action", Map.of("type", "CALL", "version", "0")));
        assertEquals(after, session.state());
    }

    @Test
    void cannotSkipAnActiveHandAndNewMatchRestoresTheStacks() {
        assertThrows(IllegalStateException.class, () -> command("next", Map.of()));
        command("action", Map.of("type", "FOLD"));
        Map<String, Object> reset = command("new", Map.of());
        assertEquals(1L, reset.get("handNumber"));
        assertEquals(0, reset.get("buttonSeat"));
        assertEquals(List.of(9_950L, 9_900L), reset.get("stacks"));
        assertEquals(150L, reset.get("pot"));
        assertEquals(2L, reset.get("version"));
    }

    @Test
    void passivePlayReachesShowdownWithPublicCardsAndCorrectSettlement() {
        Map<String, Object> state = session.state();
        for (int count = 0; !Boolean.TRUE.equals(state.get("complete")) && count < 100; count++) {
            Map<?, ?> legal = (Map<?, ?>) state.get("legal");
            state = command("action", Map.of("type", Boolean.TRUE.equals(legal.get("check")) ? "CHECK" : "CALL"));
            assertEquals(20_000L, totalChips(state));
        }
        assertEquals(true, state.get("complete"));
        assertEquals(5, ((List<?>) state.get("board")).size());
        assertEquals(List.of("4d", "Th"), state.get("opponentCards"));
        assertEquals(true, ((Map<?, ?>) state.get("result")).get("showdown"));
        assertEquals(0L, state.get("pot"));
    }

    @Test
    void repeatedAllInsFinishAMatchWithoutLosingChips() {
        Map<String, Object> state = session.state();
        for (int count = 0; !Boolean.TRUE.equals(state.get("matchOver")) && count < 500; count++) {
            if (Boolean.TRUE.equals(state.get("complete"))) {
                state = command("next", Map.of());
            } else {
                Map<?, ?> legal = (Map<?, ?>) state.get("legal");
                Map<?, ?> bet = (Map<?, ?>) legal.get("bet");
                Map<?, ?> raise = (Map<?, ?>) legal.get("raise");
                if (!raise.isEmpty() || !bet.isEmpty()) {
                    Map<?, ?> range = raise.isEmpty() ? bet : raise;
                    state = command("action", Map.of("type", raise.isEmpty() ? "BET" : "RAISE", "to", range.get("max").toString()));
                } else {
                    state = command("action", Map.of("type", Boolean.TRUE.equals(legal.get("check")) ? "CHECK" : "CALL"));
                }
            }
            assertEquals(20_000L, totalChips(state));
        }
        assertTrue(Boolean.TRUE.equals(state.get("matchOver")));
        assertEquals(true, state.get("complete"));
        assertThrows(IllegalStateException.class, () -> command("next", Map.of()));
    }

    @Test
    void replayDoesNotChangeTheGameAndHidesFutureReveals() {
        playPassively();
        Map<String, Object> before = session.state();
        Map<String, Object> replay = session.replay((String) session.state().get("matchId"), 1);
        assertEquals(before, session.state());
        assertEquals(true, replay.get("outcomeVerified"));
        List<?> steps = (List<?>) replay.get("steps");
        assertTrue(steps.size() > 10);
        var events = (List<?>) replay.get("events");
        assertEquals(steps.size() - 1, events.size());
        assertSame(replay, session.replay((String) before.get("matchId"), 1));
        assertEquals(1, session.replayComputations());
        boolean revealed = false;
        int prefix = 0;
        for (Object item : steps) {
            Map<?, ?> step = (Map<?, ?>) item;
            Map<?, ?> view = (Map<?, ?>) step.get("state");
            assertEquals(prefix, step.get("prefixEnd"));
            assertEquals(prefix, step.get("number"));
            assertFalse(step.containsKey("event"));
            assertFalse(view.containsKey("history"));
            assertThrows(UnsupportedOperationException.class, view::clear);
            Map<?, ?> event = prefix == 0 ? Map.of() : (Map<?, ?>) events.get(prefix - 1);
            if (event.get("type") != null && event.get("type").equals("showdown") && event.get("seat").equals(1)) revealed = true;
            if (event.get("type") != null && event.get("type").equals("deal_hidden")) assertFalse(event.containsKey("cards"));
            assertEquals(revealed, !((List<?>) view.get("opponentCards")).isEmpty());
            assertFalse(view.containsKey("deck"));
            assertEquals(20_000L, totalChips(view));
            for (Object fact : events.subList(0, prefix++)) {
                Map<?, ?> recorded = (Map<?, ?>) fact;
                assertFalse(recorded.get("type").equals("deal_hole") && recorded.get("seat").equals(1));
            }
        }
    }

    @Test
    void resumeRollsBackLaterHandsAndDoesNotSettleTheMatchTwice() {
        command("action", Map.of("type", "FOLD"));
        command("next", Map.of());
        assertEquals(2L, session.state().get("handNumber"));
        int decision = firstHumanDecision(session.replay((String) session.state().get("matchId"), 1));
        Map<String, Object> restored = command("resume", Map.of("hand", "1", "step", Integer.toString(decision)));
        assertEquals(1L, restored.get("handNumber"));
        assertEquals(false, restored.get("complete"));
        assertEquals(List.of(9950L, 9900L), restored.get("stacks"));
        assertEquals(1, ((List<?>) restored.get("hands")).size());
        command("action", Map.of("type", "FOLD"));
        assertEquals(List.of(9950L, 10050L), session.state().get("stacks"));
        Map<String, Object> next = command("next", Map.of());
        assertEquals(2L, next.get("handNumber"));
        assertEquals(20_000L, totalChips(next));
        assertEquals(1, next.get("buttonSeat"));
    }

    @Test
    void resumeRejectsInvalidOrStaleStepsWithoutMutatingTheMatch() {
        Map<String, Object> before = session.state();
        assertThrows(IllegalStateException.class, () -> command("resume", Map.of("hand", "1", "step", "0")));
        assertThrows(IllegalArgumentException.class, () -> command("resume", Map.of("hand", "1", "step", "999")));
        assertThrows(IllegalStateException.class, () -> command("resume", Map.of("hand", "999", "step", "4")));
        assertThrows(IllegalArgumentException.class, () -> command("resume", Map.of("hand", "x", "step", "4")));
        assertEquals(before, session.state());
        command("action", Map.of("type", "FOLD"));
        assertThrows(IllegalStateException.class, () -> send(session, "resume", Map.of("version", "0", "hand", "1", "step", "4")));
    }

    @Test
    void oldHandsAreBoundedAndNewMatchClearsTheArchive() {
        // This opponent always calls and checks against small wagers.
        GameSession longSession = new GameSession(new Random(42), new Random(0) {
            private static final long serialVersionUID = 1L;
            @Override public double nextDouble() { return 0.5; }
        });
        for (int count = 0; count < 25; count++) {
            while (!Boolean.TRUE.equals(longSession.state().get("complete"))) {
                Map<String, Object> state = longSession.state();
                Map<?, ?> legal = (Map<?, ?>) state.get("legal");
                send(longSession, "action", Map.of("version", state.get("version").toString(),
                        "type", Boolean.TRUE.equals(legal.get("check")) ? "CHECK" : "CALL"));
            }
            send(longSession, "next", Map.of("version", longSession.state().get("version").toString()));
        }
        assertEquals(20, ((List<?>) longSession.state().get("hands")).size());
        assertThrows(IllegalStateException.class, () -> longSession.replay((String) longSession.state().get("matchId"), 1));
        send(longSession, "new", Map.of("version", longSession.state().get("version").toString()));
        assertEquals(1, ((List<?>) longSession.state().get("hands")).size());
        assertThrows(IllegalStateException.class, () -> longSession.replay((String) longSession.state().get("matchId"), 26));
    }

    @Test
    void resumeUsesTheSelectedReplayAndRejectsLaterUpdates() {
        var before = session.state();
        String matchId = (String) before.get("matchId");
        command("action", Map.of("type", "FOLD"));
        var replay = session.replay(matchId, 1);
        assertEquals(1L, replay.get("version"));
        assertEquals(before.get("handId"), replay.get("handId"));
        var input = Map.of("matchId", matchId, "handId", (String) replay.get("handId"),
                "hand", "1", "step", "4", "version", replay.get("version").toString());
        var restored = session.command("resume", input);
        assertEquals(2L, restored.get("version"));
        assertEquals(before.get("history"), restored.get("history"));
        assertEquals("STALE_VERSION", assertThrows(TableConflict.class,
                () -> session.command("resume", input)).code);
        assertEquals(restored, session.state());
        command("action", Map.of("type", "CALL"));
        assertFalse(session.state().get("history").toString().contains("FOLD"));
    }

    @Test
    void foldAndResumeInvalidateTheCachedReplay() {
        String matchId = session.state().get("matchId").toString();
        var original = session.replay(matchId, 1);
        assertSame(original, session.replay(matchId, 1));
        command("action", Map.of("type", "FOLD"));
        var folded = session.replay(matchId, 1);
        assertNotSame(original, folded);
        assertSame(folded, session.replay(matchId, 1));
        assertEquals(2, session.replayComputations());
        assertEquals(7, ((List<?>) folded.get("events")).size());
        assertEquals(8, ((List<?>) folded.get("steps")).size());
        for (Object item : (List<?>) folded.get("steps")) {
            var step = (Map<?, ?>) item;
            var view = (Map<?, ?>) step.get("state");
            assertEquals(List.of(), view.get("opponentCards"));
            assertEquals(step.get("number").equals(4), step.get("canResume"));
        }
        assertEquals(Map.of("type", "deal_hidden", "seat", 1), ((List<?>) folded.get("events")).get(3));
        command("resume", Map.of("hand", "1", "step", "4"));
        var restored = session.replay(matchId, 1);
        assertEquals(3, session.replayComputations());
        assertEquals(original.get("events"), restored.get("events"));
        assertEquals(original.get("steps"), restored.get("steps"));
    }

    @Test
    void longReplayPreservesEachVisiblePrefixAndShrinksTheResponse() {
        var hand = HandEngine.start(new GameConfig(1, 2), new HandMeta("long", List.of("a", "b")),
                SeatChips.of(10000, 10000), 0, Deck.shuffled(42));
        for (int i = 0; i < 256; i++) {
            var action = i == 255 ? Action.fold() : Action.raiseTo(HandEngine.legalActions(hand).raise().orElseThrow().minTo());
            hand = HandEngine.apply(hand, hand.actingSeat().orElseThrow(), action);
        }
        var result = HandReplayer.replay(hand.history());
        var compact = GameSession.replayResponse("match", 1, 0, hand, result, Map.of());
        var events = (List<?>) compact.get("events");
        var steps = (List<?>) compact.get("steps");
        assertEquals(hand.history().events().size(), events.size());
        var oldSteps = new java.util.ArrayList<Map<String, Object>>();
        for (int i = 0; i < steps.size(); i++) {
            var step = (Map<?, ?>) steps.get(i);
            var view = (Map<?, ?>) step.get("state");
            var snapshot = result.steps().get(i).snapshot().forPlayer(0);
            var prefix = events.subList(0, i).stream()
                    .filter(e -> !"deal_hidden".equals(((Map<?, ?>) e).get("type"))).toList();
            assertEquals(snapshot.history().events().stream().map(event -> event.type()).toList(),
                    prefix.stream().map(e -> ((Map<?, ?>) e).get("type")).toList());
            assertEquals(snapshot.stacks().values(), view.get("stacks"));
            assertEquals(snapshot.pot(), view.get("pot"));
            assertEquals(List.of(), view.get("opponentCards"));
            var oldView = new java.util.LinkedHashMap<Object, Object>(view);
            oldView.put("history", prefix);
            oldSteps.add(Map.of("number", i, "event", i == 0 ? Map.of() : events.get(i - 1),
                    "state", oldView, "canResume", step.get("canResume")));
        }
        var old = Map.of("version", 0, "handNumber", 1, "outcomeVerified", true, "steps", oldSteps);
        int before = Json.encode(old).getBytes(StandardCharsets.UTF_8).length;
        int after = Json.encode(compact).getBytes(StandardCharsets.UTF_8).length;
        assertTrue(after < before);
        System.out.printf("Replay bytes (256 actions): %d -> %d%n", before, after);
    }

    @Test
    void changingTheArchivedHandReplacesTheOnlyCacheEntry() {
        var state = session.state();
        var matchId = (String) state.get("matchId");
        command("action", Map.of("type", "FOLD"));
        command("next", Map.of());
        var first = session.replay(matchId, 1);
        var second = session.replay(matchId, 2);
        assertSame(second, session.replay(matchId, 2));
        var again = session.replay(matchId, 1);
        assertEquals(first, again);
        assertNotSame(first, again);
        assertEquals(3, session.replayComputations());
    }

    @Test
    void newMatchKeepsInitialSettingsAcrossSeatChangesAndResume() {
        var settings = Map.of("agentId", "calling-v1", "humanStack", "600", "botStack", "350",
                "smallBlind", "5", "bigBlind", "10", "buttonSeat", "1");
        var first = command("new", settings);
        assertEquals(1L, first.get("version"));
        assertEquals(1, first.get("buttonSeat"));
        assertEquals(List.of(590L, 340L), first.get("stacks"));
        assertEquals(20L, first.get("pot"));
        assertEquals(true, ((Map<?, ?>) first.get("legal")).get("check"));
        var expected = Map.of("agentId", "calling-v1", "humanStack", 600L, "botStack", 350L,
                "smallBlind", 5L, "bigBlind", 10L, "buttonSeat", 1);
        assertEquals(expected, first.get("matchSettings"));
        playPassively();
        var next = command("next", Map.of());
        assertEquals(0, next.get("buttonSeat"));
        assertEquals(expected, next.get("matchSettings"));
        assertEquals(15L, next.get("pot"));
        assertEquals(950L, totalChips(next));
        var replay = session.replay((String) first.get("matchId"), 1);
        assertEquals(expected, replay.get("matchSettings"));
        var restored = command("resume", Map.of("hand", "1", "step", String.valueOf(firstHumanDecision(replay))));
        for (String key : List.of("matchId", "matchSettings", "history", "stacks", "buttonSeat", "holeCards")) {
            assertEquals(first.get(key), restored.get(key), key);
        }
        assertEquals(40L, command("action", Map.of("type", "RAISE", "to", "20")).get("pot"));
    }

    @Test
    void automaticBlindsNeedNoBotDecisionEvenAtTheStackLimit() {
        var table = new GameSession(new Random(42), new Random(7) {
            private static final long serialVersionUID = 1L;
            @Override public double nextDouble() { throw new AssertionError("Unexpected decision"); }
        });
        var result = send(table, "new", Map.of("humanStack", "1000000000000", "botStack", "1000000000000",
                "smallBlind", "1000000000000", "bigBlind", "1000000000000", "buttonSeat", "1"));
        assertEquals(true, result.get("complete"));
        assertEquals(SeatChips.MAX_TOTAL, totalChips(result));
        assertEquals(0L, result.get("pot"));
    }

    @Test
    void failedAutomaticActionCannotPublishAnUnversionedPlayerMove() {
        var faulty = new GameSession(new Random(42), new Random(7) {
            private static final long serialVersionUID = 1L;
            @Override public double nextDouble() { throw new IllegalStateException("test failure"); }
        });
        var before = faulty.state();
        var replay = faulty.replay((String) before.get("matchId"), 1);
        assertThrows(IllegalStateException.class, () -> send(faulty, "new", Map.of("buttonSeat", "1", "botStack", "800")));
        assertEquals(before, faulty.state());
        assertSame(replay, faulty.replay((String) before.get("matchId"), 1));
        assertThrows(IllegalStateException.class, () -> send(faulty, "action", Map.of("type", "CALL")));
        assertEquals(before, faulty.state());
        assertSame(replay, faulty.replay((String) before.get("matchId"), 1));
    }

    private void playPassively() {
        while (!Boolean.TRUE.equals(session.state().get("complete"))) {
            Map<?, ?> legal = (Map<?, ?>) session.state().get("legal");
            command("action", Map.of("type", Boolean.TRUE.equals(legal.get("check")) ? "CHECK" : "CALL"));
        }
    }

    private static int firstHumanDecision(Map<String, Object> replay) {
        for (Object item : (List<?>) replay.get("steps")) {
            Map<?, ?> step = (Map<?, ?>) item;
            if (Boolean.TRUE.equals(step.get("canResume"))) return (Integer) step.get("number");
        }
        throw new AssertionError("No human decision found");
    }

    private Map<String, Object> command(String command, Map<String, String> fields) {
        return send(session, command, fields);
    }

    static Map<String, Object> send(GameSession session, String command, Map<String, String> fields) {
        var input = new java.util.HashMap<>(fields);
        var target = command.equals("resume") ? session.replay((String) session.state().get("matchId"), Long.parseLong(fields.get("hand"))) : session.state();
        for (String key : List.of("matchId", "handId", "version")) {
            input.putIfAbsent(key, target.get(key).toString());
        }
        return session.command(command, input);
    }

    private static long totalChips(Map<?, ?> state) {
        List<?> stacks = (List<?>) state.get("stacks");
        return (Long) stacks.get(0) + (Long) stacks.get(1) + (Long) state.get("pot");
    }
}
