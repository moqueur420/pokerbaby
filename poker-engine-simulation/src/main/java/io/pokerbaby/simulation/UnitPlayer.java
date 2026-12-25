package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandHistory;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.HandResult;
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
    private final AgentFactory agentA;
    private final AgentFactory agentB;
    private final LongFunction<Deck> decks;

    UnitPlayer(RunConfig config, AgentRegistry registry) {
        this(config, registry, Deck::shuffled);
    }

    UnitPlayer(RunConfig config, AgentRegistry registry, LongFunction<Deck> decks) {
        this.config = config;
        config.validateAgents(registry);
        this.agentA = registry.require(config.agentA());
        this.agentB = registry.require(config.agentB());
        this.decks = decks;
    }

    void play(long unit, Summary totals, Output output) throws IOException {
        validate(unit);
        if (config.mode().equals("match")) {
            totals.match(match(unit, totals, output));
        } else {
            var seeds = Pb1.seeds(config, unit, 0);
            settle(unit, 0, single(unit, 0, seeds), totals, output);
            if (config.mode().equals("paired")) {
                SimulationException.checkInterrupted();
                settle(unit, 1, single(unit, 1, seeds), totals, output);
            }
        }
        totals.units++;
    }

    private void validate(long unit) {
        SimulationException.checkInterrupted();
        if (unit < 0 || unit >= config.units()) throw new SimulationException(2, "Invalid unit: " + unit, null);
    }

    HandStepper firstHand(long unit) {
        validate(unit);
        if (config.mode().equals("match")) {
            return next(unit, start(unit), HandPlayers.create(agentA, agentB, unit, 0));
        }
        return single(unit, 0, Pb1.seeds(config, unit, 0));
    }

    private HandStepper single(long unit, int leg, Pb1 seeds) {
        int button = config.mode().equals("paired") ? config.buttonSeat() : button(unit);
        var meta = new HandMeta(config.mode() + "-" + unit + "-" + leg + "-0", leg == 0 ? FORWARD : REVERSE);
        var state = HandEngine.start(config.blinds(), meta, config.stacks(), button, decks.apply(seeds.deck()));
        return new HandStepper(unit, leg, 0, state, HandPlayers.create(agentA, agentB, unit, leg), seeds.streams());
    }

    private MatchState start(long unit) {
        return MatchState.start("match-" + unit, FORWARD, config.blinds(), config.stacks(), button(unit));
    }

    private HandStepper next(long unit, MatchState match, HandPlayers players) {
        long h = match.completedHands();
        var seeds = Pb1.seeds(config, unit, h);
        var state = match.nextHand(decks.apply(seeds.deck()));
        return new HandStepper(unit, 0, h, state, players, seeds.streams());
    }

    MatchState match(long unit, Summary totals, Output output) throws IOException {
        var match = start(unit);
        var players = HandPlayers.create(agentA, agentB, unit, 0);
        while (!match.isOver() && match.completedHands() < config.maxHandsPerMatch()) {
            SimulationException.checkInterrupted();
            match = match.afterHand(settle(unit, 0, next(unit, match, players), totals, output));
        }
        return match;
    }

    private int button(long unit) {
        return config.buttonSeat() ^ (int) (unit & 1);
    }

    private HandResult settle(long unit, int leg, HandStepper table, Summary totals, Output output)
            throws IOException {
        try (table) {
            var step = table.current();
            while (step instanceof HandStepper.Request request) {
                step = table.decide(request.requestId());
            }
            var finished = (HandStepper.Finished) step;
            totals.settled(finished.result(), leg, finished.decisions());
            output.hand(unit, finished.history());
            return finished.result();
        }
    }
}
