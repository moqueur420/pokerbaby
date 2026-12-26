package io.pokerbaby.simulation;

import io.pokerbaby.agents.AgentFactory;
import io.pokerbaby.agents.AgentRegistry;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandHistory;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.MatchState;
import io.pokerbaby.engine.json.HistoryFormatException;

import java.io.IOException;
import java.util.ArrayList;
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
    private final ExperienceFile experience;

    UnitPlayer(RunConfig config, AgentRegistry registry) {
        this(config, registry, Deck::shuffled);
    }

    UnitPlayer(RunConfig config, AgentRegistry registry, LongFunction<Deck> decks) {
        this.experience = null;
        this.config = config;
        config.validateAgents(registry);
        this.agentA = registry.require(config.agentA());
        this.agentB = registry.require(config.agentB());
        this.decks = decks;
    }

    private UnitPlayer(UnitPlayer source, ExperienceFile experience) {
        this.config = source.config;
        this.agentA = source.agentA;
        this.agentB = source.agentB;
        this.decks = source.decks;
        this.experience = experience;
    }

    UnitPlayer recording(ExperienceFile file) {
        return file == null ? this : new UnitPlayer(this, file);
    }

    HandStepper firstHand(long unit) {
        return new Cursor(unit).table;
    }

    void play(long unit, Summary totals, Output output) {
        var match = playLocal(unit, totals, output);
        if (match != null) totals.match(match);
        totals.units++;
    }

    MatchState playLocal(long unit, Summary totals, Output output) {
        try (var cursor = new Cursor(unit)) {
            do {
                cursor.advanceLocal(false);
            } while (cursor.settle(totals, output));
            return cursor.match;
        }
    }

    void play(long from, long to, Summary totals, Output output, BatchService batches) {
        if (batches == null) {
            for (long k = from; k < to; k++) play(k, totals, output);
            return;
        }
        var active = new ArrayList<Cursor>();
        var ready = new ArrayList<HandStepper>();
        int width = batches.acquire(to - from);
        try {
            long next = from;
            while (next < to || !active.isEmpty()) {
                SimulationException.checkInterrupted();
                long firstReady = 0;
                ready.clear();
                for (int i = 0; i < width && (i < active.size() || next < to); i++) {
                    if (i == active.size()) active.add(new Cursor(next++));
                    var cursor = active.get(i);
                    if (cursor.advanceLocal(true) instanceof HandStepper.Evaluation) {
                        if (ready.isEmpty()) firstReady = System.nanoTime();
                        ready.add(cursor.table);
                    }
                    if (batches.full(ready.size(), firstReady)) break;
                }
                // Never wait for a full batch when there are no other ready tables.
                if (!ready.isEmpty()) batches.advance(ready);

                // Only the first unit may open another hand. Later units can wait with
                // one current hand each, regardless of the possible length of a match.
                int settled = 0;
                while (settled < active.size()) {
                    Cursor head = active.get(settled);
                    if (!(head.table.current() instanceof HandStepper.Finished) || head.settle(totals, output)) break;
                    if (head.match != null) totals.match(head.match);
                    totals.units++;
                    settled++;
                }
                if (settled > 0) active.subList(0, settled).clear();
            }
        } finally {
            active.forEach(Cursor::close);
            batches.release(width);
        }
    }

    private final class Cursor implements AutoCloseable {
        private final long unit;
        private final int button;
        private final HandPlayers players;
        private MatchState match;
        private int leg;
        private HandStepper table;

        Cursor(long unit) {
            SimulationException.checkInterrupted();
            if (unit < 0 || unit >= config.units()) throw new SimulationException(2, "Invalid unit: " + unit, null);
            this.unit = unit;
            button = config.mode().equals("paired") ? config.buttonSeat() : config.buttonSeat() ^ (int) (unit & 1);
            if (config.mode().equals("match")) {
                match = MatchState.start("match-" + unit, FORWARD, config.blinds(), config.stacks(), button);
                players = HandPlayers.create(agentA, agentB, unit, 0);
            } else {
                players = null;
            }
            table = open();
        }

        private HandStepper open() {
            long hand = match == null ? 0 : match.completedHands();
            var seeds = Pb1.seeds(config, unit, hand);
            var deck = decks.apply(seeds.deck());
            if (match != null) {
                return new HandStepper(unit, 0, hand, match.nextHand(deck), players, seeds.streams(), experience);
            }
            var meta = new HandMeta(config.mode() + "-" + unit + "-" + leg + "-0", leg == 0 ? FORWARD : REVERSE);
            var state = HandEngine.start(config.blinds(), meta, config.stacks(), button, deck);
            return new HandStepper(unit, leg, 0, state, HandPlayers.create(agentA, agentB, unit, leg),
                    seeds.streams(), experience);
        }

        HandStepper.Step advanceLocal(boolean deferModels) {
            var step = table.current();
            while (step instanceof HandStepper.Request request) {
                if (deferModels && step instanceof HandStepper.Evaluation) break;
                step = table.decide(request.requestId());
            }
            return step;
        }

        boolean settle(Summary totals, Output output) {
            var finished = (HandStepper.Finished) table.current();
            long hand = match == null ? 0 : match.completedHands();
            try {
                if (experience != null) {
                    experience.end(HandEnd.of(unit, leg, hand, finished.result()), finished.decisions());
                }
                totals.settled(finished.result(), leg, finished.decisions());
                output.hand(unit, finished.history());
            } catch (HistoryFormatException error) {
                throw new SimulationException(4, error.getMessage(), error, unit, leg, hand, null, null, null);
            } catch (IOException error) {
                throw SimulationException.io(error, unit, leg, hand);
            } finally {
                table.close();
            }
            if (match != null) {
                match = match.afterHand(finished.result());
                if (match.isOver() || match.completedHands() >= config.maxHandsPerMatch()) return false;
            } else if (leg == 0 && config.mode().equals("paired")) {
                leg++;
            } else {
                return false;
            }
            SimulationException.checkInterrupted();
            table = open();
            return true;
        }

        @Override public void close() {
            table.close();
        }
    }
}
