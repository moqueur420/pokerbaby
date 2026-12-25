package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.agents.AgentTurn;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandHistory;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.HandResult;
import io.pokerbaby.engine.HandState;
import io.pokerbaby.engine.MatchState;

import java.io.IOException;
import java.util.List;
import java.util.function.LongFunction;

/** The unit is the smallest independent job. Only settled histories leave this executor. */
final class UnitPlayer {
    @FunctionalInterface
    interface Output {
        void hand(long unit, HandHistory history) throws IOException;
    }

    private static final List<String> FORWARD = List.of("A", "B");
    private static final List<String> REVERSE = List.of("B", "A");
    private final RunConfig config;
    private final AgentRegistry registry;
    private final LongFunction<Deck> decks;

    UnitPlayer(RunConfig config, AgentRegistry registry) {
        this(config, registry, Deck::shuffled);
    }

    UnitPlayer(RunConfig config, AgentRegistry registry, LongFunction<Deck> decks) {
        this.config = config;
        config.validateAgents(registry);
        this.registry = registry;
        this.decks = decks;
    }

    void play(long unit, Summary totals, Output output) throws IOException {
        SimulationException.checkInterrupted();
        if (unit < 0 || unit >= config.units()) throw new IllegalArgumentException("Invalid unit: " + unit);
        if (config.mode().equals("match")) {
            MatchState result = match(unit, totals, output);
            totals.match(result);
        } else {
            var seeds = Pb1.seeds(config, unit, 0);
            boolean paired = config.mode().equals("paired");
            int button = paired ? config.buttonSeat() : button(unit);
            for (int leg = 0; leg < (paired ? 2 : 1); leg++) {
                var meta = new HandMeta(config.mode() + "-" + unit + "-" + leg + "-0", leg == 0 ? FORWARD : REVERSE);
                var state = HandEngine.start(config.blinds(), meta, config.stacks(), button, decks.apply(seeds.deck()));
                settle(unit, leg, 0, state, seeds, players(unit, leg), totals, output);
            }
        }
        totals.units++;
    }

    MatchState match(long unit, Summary totals, Output output) throws IOException {
        var match = MatchState.start("match-" + unit, FORWARD, config.blinds(), config.stacks(), button(unit));
        var players = players(unit, 0);
        while (!match.isOver() && match.completedHands() < config.maxHandsPerMatch()) {
            SimulationException.checkInterrupted();
            long h = match.completedHands();
            var seeds = Pb1.seeds(config, unit, h);
            var state = match.nextHand(decks.apply(seeds.deck()));
            match = match.afterHand(settle(unit, 0, h, state, seeds, players, totals, output));
        }
        return match;
    }

    private int button(long unit) {
        return config.buttonSeat() ^ (int) (unit & 1);
    }

    private AgentRegistry.Players players(long unit, int leg) {
        try {
            return registry.createPlayers(config.agentA(), config.agentB());
        } catch (RuntimeException e) {
            throw new SimulationException(3, "Agent factory failed", e, unit, leg, 0L, null, null, null);
        }
    }

    private HandResult settle(long unit, int leg, long index, HandState state, Pb1 seeds,
                              AgentRegistry.Players players, Summary totals, Output output) throws IOException {
        var streams = seeds.streams();
        int decisions = 0;
        while (!state.isComplete()) {
            SimulationException.checkInterrupted();
            int seat = state.actingSeat().orElseThrow();
            // The leg is also the seat of logical player A in every mode.
            boolean isA = seat == leg;
            if (decisions == RunConfig.ACTION_LIMIT) {
                throw new SimulationException(4, "ACTION_LIMIT", null, unit, leg, index, decisions,
                        isA ? "A" : "B", isA ? config.agentA() : config.agentB());
            }
            try {
                state = AgentTurn.play(state, seat, isA ? players.a() : players.b(), isA ? streams.a() : streams.b());
            } catch (RuntimeException e) {
                throw new SimulationException(3, "Agent decision failed: " + e.getClass().getSimpleName(), e,
                        unit, leg, index, decisions, isA ? "A" : "B", isA ? config.agentA() : config.agentB());
            }
            decisions++;
        }
        var result = state.result().orElseThrow();
        totals.settled(result, leg, decisions);
        output.hand(unit, state.history());
        return result;
    }
}
