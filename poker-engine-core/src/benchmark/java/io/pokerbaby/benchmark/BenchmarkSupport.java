package io.pokerbaby.benchmark;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.LongSupplier;

/** Common warmup and median reporting for standalone, single-thread measurements. */
public final class BenchmarkSupport {
    private static final long PASS_NANOS = 1_000_000_000L;
    private static volatile long sink;

    private BenchmarkSupport() {
    }

    /** Prints the runtime context without starting additional application threads. */
    public static void environment() {
        System.out.println("Java: " + System.getProperty("java.runtime.version"));
        System.out.println("Vendor: " + System.getProperty("java.vendor"));
        System.out.println("VM: " + System.getProperty("java.vm.name"));
        System.out.println("OS: " + System.getProperty("os.name") + " / " + System.getProperty("os.arch"));
        System.out.println("Processor: " + System.getenv("PROCESSOR_IDENTIFIER"));
        System.out.println("Active processors: " + Runtime.getRuntime().availableProcessors());
        System.out.println("Each case: 2 warmups, then 3 measurements, >=1 s each; current-thread allocations");
    }

    /**
     * Warms and measures a reproducible batch; callbacks run once per batch, not per operation.
     * @param name measurement label
     * @param operations number of operations in each batch
     * @param batch work returning a consumed checksum
     */
    public static void measure(String name, int operations, LongSupplier batch) {
        System.out.println("Case: " + name + "; operations/batch=" + operations);
        ThreadMXBean memory = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        if (memory == null || !memory.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("Benchmark requires thread allocation counters");
        }
        if (!memory.isThreadAllocatedMemoryEnabled()) memory.setThreadAllocatedMemoryEnabled(true);
        double[] rates = new double[3];
        long checksum = 0;
        for (int pass = -2; pass < rates.length; pass++) {
            long before = memory.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            long completed = 0;
            long nanos;
            do {
                sink = batch.getAsLong();
                if (pass == -2 && completed == 0) checksum = sink;
                if (sink != checksum) throw new IllegalStateException("Changed batch checksum: " + name);
                completed += operations;
                nanos = System.nanoTime() - start;
            } while (nanos < PASS_NANOS);
            long allocated = memory.getCurrentThreadAllocatedBytes() - before;
            double rate = completed * 1_000_000_000.0 / nanos;
            if (pass >= 0) rates[pass] = rate;
            System.out.printf(Locale.ROOT,
                    "  %s %d: %d operations, %.6f s, %.0f operations/s; checksum=%d; bytes/op=%.4f%n",
                    pass < 0 ? "Warmup" : "Pass", pass < 0 ? pass + 3 : pass + 1, completed,
                    nanos / 1_000_000_000.0, rate, checksum, (double) allocated / completed);
        }
        Arrays.sort(rates);
        System.out.printf(Locale.ROOT, "Median %s: %.0f operations/s; spread=%.1f%%%n",
                name, rates[1], (rates[2] - rates[0]) * 100.0 / rates[1]);
    }
}
