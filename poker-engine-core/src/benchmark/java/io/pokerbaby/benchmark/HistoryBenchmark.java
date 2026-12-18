package io.pokerbaby.benchmark;

import io.pokerbaby.engine.Action;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.GameConfig;
import io.pokerbaby.engine.HandEngine;
import io.pokerbaby.engine.HandHistory;
import io.pokerbaby.engine.HandMeta;
import io.pokerbaby.engine.HandReplayer;
import io.pokerbaby.engine.HandState;
import io.pokerbaby.engine.ReplayResult;
import io.pokerbaby.engine.SeatChips;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

@State(Scope.Thread)
@Fork(value = 3, jvmArgs = {"-Xms512m", "-Xmx512m", "-XX:ActiveProcessorCount=1", "-XX:+UseSerialGC"})
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class HistoryBenchmark {
    @Param({"8", "64", "256", "1024", "2048"})
    public int length;
    private static final Deck DECK = Deck.shuffled(42);
    private static final HandMeta META = new HandMeta("long", List.of("p0", "p1"));
    private static final GameConfig CONFIG = new GameConfig(1, 2);
    private static final SeatChips STACKS = SeatChips.of(10000, 10000);
    private HandHistory history;

    @Setup
    public void prepare() {
        var result = play(null);
        history = result.history();
        if (history.events().size() != length + 6
                || !result.stacks().equals(SeatChips.of(10000 + 2L * (length - 1), 10000 - 2L * (length - 1)))) {
            throw new IllegalStateException("Unexpected long hand");
        }
    }

    private HandState play(Blackhole sink) {
        HandState state = HandEngine.start(CONFIG, META, STACKS, 0, DECK);
        for (int i = 0; i < length; i++) {
            int seat = state.actingSeat().orElseThrow();
            var view = state.viewFor(seat);
            if (sink != null) sink.consume(view);
            var action = i + 1 == length ? Action.fold() : Action.raiseTo(view.legalActions().raise().orElseThrow().minTo());
            state = HandEngine.apply(state, seat, action);
        }
        return state;
    }

    @Benchmark
    public HandState game(Blackhole sink) {
        return play(sink);
    }

    @Benchmark
    public ReplayResult replay() {
        return HandReplayer.replay(history);
    }
}
