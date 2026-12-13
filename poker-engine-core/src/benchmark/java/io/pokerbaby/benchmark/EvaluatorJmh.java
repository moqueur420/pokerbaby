package io.pokerbaby.benchmark;

import io.pokerbaby.engine.Card;
import io.pokerbaby.engine.Deck;
import io.pokerbaby.engine.HandEvaluator;
import io.pokerbaby.engine.HandRank;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

@State(Scope.Thread)
@Fork(value = 3, jvmArgs = {"-Xms512m", "-Xmx512m", "-XX:ActiveProcessorCount=1", "-XX:+UseSerialGC"})
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
public class EvaluatorJmh {
    private final List<List<Card>> corpus = new ArrayList<>();
    private final long[] masks = new long[4096];
    private int index;

    @Setup
    public void prepare() {
        var random = new Random(20261113);
        for (int i = 0; i < 4096; i++) {
            corpus.add(List.copyOf(Deck.shuffled(random).cards().subList(0, 7)));
            for (Card card : corpus.get(i)) masks[i] |= 1L << (4 * card.rank().ordinal() + card.suit().ordinal());
        }
    }

    @Benchmark
    public int strength() {
        return HandEvaluator.strength(masks[index++ & 4095]);
    }

    @Benchmark
    public HandRank evaluate() {
        return HandEvaluator.evaluate(corpus.get(index++ & 4095));
    }
}
