package io.pokerbaby.benchmark;

import io.pokerbaby.engine.SeatChips;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

/** Measures the same updates as ValueBenchmark with JMH consumption and allocation profiling. */
@State(Scope.Thread)
@Fork(value = 3, jvmArgs = {"-Xms512m", "-Xmx512m", "-XX:ActiveProcessorCount=1", "-XX:+UseSerialGC"})
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
public class ChipUpdatesJmh {
    private static final int BATCH = 10_000_000;
    private final SeatChips[] chips = new SeatChips[4096];

    @Setup
    public void prepare() {
        for (int i = 0; i < chips.length; i++) {
            chips[i] = SeatChips.of(10_000 + i, 20_000 + i);
        }
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    public long update(Blackhole sink) {
        long checksum = 0;
        for (int i = 0; i < BATCH; i++) {
            SeatChips result = chips[i & (chips.length - 1)].with(i & 1, (i & 65_535) + 1L);
            checksum += result.total();
            sink.consume(result);
        }
        if (checksum != 497_637_694_464L) throw new IllegalStateException("Changed chip total");
        return checksum;
    }
}
