package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentDescriptor;
import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.agents.PokerAgent;
import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.HandEvent;
import io.pokerbaby.engine.HandHistory;
import io.pokerbaby.engine.HandReplayer;
import io.pokerbaby.engine.SeatChips;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static io.pokerbaby.simulation.Fixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class UnitPlayerTest {
    @ParameterizedTest
    @ValueSource(strings = {"independent", "paired", "match"})
    void fiveUnitsRespectBoundariesButtonsSeatsAndChipTransfer(String mode) throws IOException {
        String json = mode.equals("match")
                ? settings("match", Map.of("units", 5, "buttonSeat", 1, "maxHandsPerMatch", 20))
                : settings("pairs", Map.of("units", 5, "mode", mode, "buttonSeat", 1));
        var config = config(json);
        var player = new UnitPlayer(config, AgentRegistry.standard());
        var totals = new Summary();
        long actions = 0;
        for (int k = 0; k < 5; k++) {
            var histories = new ArrayList<HandHistory>();
            player.play(k, totals, (unit, history) -> histories.add(history));
            switch (mode) {
                case "paired" -> assertEquals(2, histories.size());
                case "match" -> assertTrue(histories.size() >= 1 && histories.size() <= 20);
                default -> assertEquals(1, histories.size());
            }
            SeatChips stacks = config.stacks();
            for (int i = 0; i < histories.size(); i++) {
                var history = histories.get(i);
                var header = history.header();
                assertEquals(stacks, header.startingStacks());
                assertEquals(mode.equals("paired") ? 1 : (1 + k + i) % 2, header.buttonSeat());
                assertEquals(mode.equals("match") ? "match-" + k + "-h" + (i + 1) : mode + "-" + k + "-" + i + "-0",
                        header.meta().handId());
                assertEquals(mode.equals("paired") && i == 1 ? List.of("B", "A") : List.of("A", "B"),
                        header.meta().playerIds());
                assertTrue(header.meta().startedAt().isEmpty());
                var replay = HandReplayer.replay(history);
                assertTrue(replay.outcomeVerified());
                if (mode.equals("match")) stacks = replay.lastSnapshot().stacks();
                actions += history.events().stream().filter(HandEvent.ActionTaken.class::isInstance).count();
            }
            if (mode.equals("match") && histories.size() < 20) assertTrue(stacks.values().contains(0L));
        }
        totals.validate(config, 5);
        assertEquals(actions, totals.decisions);
        assertThrows(IllegalArgumentException.class, () -> player.play(5, totals, (k, h) -> fail()));
        assertThrows(IllegalArgumentException.class, () -> player.play(-1, totals, (k, h) -> fail()));
    }

    @Test
    void logicalPlayersOwnTheRandomStreamsOnBothLegsAndSeeOnlyTheirOwnCards() throws IOException {
        var config = config(settings("pairs", Map.of("agentA", "probe", "agentB", "probe")));
        var seeds = Pb1.seeds(config, 3, 0);
        var decks = new ArrayList<Deck>();
        var players = new AtomicInteger();
        var decisions = new AtomicInteger();
        var registry = new AgentRegistry();
        registry.register(new AgentFactory.Direct(AgentDescriptor.standard("probe"), () -> {
            boolean isA = players.getAndIncrement() % 2 == 0;
            var expected = new Random(isA ? seeds.a() : seeds.b());
            return (view, rng) -> {
                assertEquals(isA ? "A" : "B", view.meta().playerId(view.seat()));
                assertTrue(view.isMyTurn());
                assertTrue(view.opponentCards().isEmpty());
                assertFalse(view.history().events().stream().anyMatch(event ->
                        event instanceof HandEvent.DealHole hole && hole.seat() != view.seat()));
                for (int i = 0; i < (isA ? 7 : 1); i++) assertEquals(expected.nextLong(), rng.nextLong());
                decisions.incrementAndGet();
                return view.legalActions().canCheck() ? Action.check() : Action.call();
            };
        }));
        var player = new UnitPlayer(config, registry, seed -> {
            Deck deck = Deck.shuffled(seed);
            decks.add(deck);
            return deck;
        });
        player.play(3, new Summary(), (k, h) -> assertEquals(3L, k));
        assertEquals(4, players.get());
        assertEquals(16, decisions.get());
        assertEquals(List.of(Deck.shuffled(seeds.deck()), Deck.shuffled(seeds.deck())), decks);
    }

    @Test
    void invalidAgentCannotSubstituteAnActionOrLeakItsPrivateMessage() throws IOException {
        var config = config(settings("pairs", Map.of("agentA", "broken")));
        for (PokerAgent agent : List.<PokerAgent>of((v, r) -> null, (v, r) -> Action.check(),
                (v, r) -> Action.raiseTo(199), (v, r) -> { throw new IllegalStateException("private cards"); })) {
            var registry = AgentRegistry.standard();
            registry.register(new AgentFactory.Direct(AgentDescriptor.standard("broken"), () -> agent));
            var totals = new Summary();
            var player = new UnitPlayer(config, registry);
            var failure = assertThrows(SimulationException.class, () ->
                    player.play(3, totals, (k, h) -> fail("No completed hand")));
            assertEquals(3, failure.code());
            var detail = failure.diagnostic("test");
            assertEquals(3L, detail.get("unit"));
            assertEquals(0, detail.get("leg"));
            assertEquals(0L, detail.get("handIndex"));
            assertEquals(0, detail.get("decisionIndex"));
            assertEquals("A", detail.get("actor"));
            assertEquals("broken", detail.get("agentId"));
            assertFalse(Json.encode(detail).contains("private cards"));
            assertEquals(0, totals.hands);
        }
    }
}
