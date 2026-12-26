package io.pokerbaby.simulation;

import java.io.IOException;
import java.util.HashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;

/** A single coordinator commits contiguous blocks. Worker failures bypass the ordering buffer. */
final class BlockScheduler {
    @FunctionalInterface
    interface Worker {
        Block.Prepared play(Block block) throws IOException;
    }

    @FunctionalInterface
    interface Coordinator {
        void accept(Block.Prepared result) throws IOException;
    }

    private volatile SimulationException failure;

    void run(RunConfig config, Worker worker, Coordinator coordinator) {
        run(config, 0, worker, coordinator);
    }

    void run(RunConfig config, long nextBlock, Worker worker, Coordinator coordinator) {
        var factory = Thread.ofPlatform().name("pokerbaby-sim-", 0).factory();
        try (var pool = Executors.newFixedThreadPool(config.threads(), factory)) {
            var completions = new ExecutorCompletionService<Block.Prepared>(pool);
            try {
                long count = Math.ceilDiv(config.units(), config.blockSize());
                long issued = nextBlock;
                long committed = nextBlock;
                var ready = new HashMap<Long, Block.Prepared>();
                while (committed < count) {
                    // Count pending, running AND already finished blocks against the same window.
                    while (issued < count && issued - committed < 2L * config.threads()) {
                        submit(completions, worker, Block.at(config, issued));
                        issued++;
                    }
                    var result = completions.take().get();
                    checkRunning();
                    long number = result.block().number();
                    if (number < committed || number >= issued || ready.putIfAbsent(number, result) != null) {
                        throw new SimulationException(4, "Unexpected block number: " + number, null);
                    }
                    for (var next = ready.remove(committed); next != null; next = ready.remove(committed)) {
                        checkRunning();
                        coordinator.accept(next);
                        committed++;
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw stop(new SimulationException(130, "Interrupted", interrupted));
            } catch (ExecutionException failed) {
                if (failed.getCause() instanceof Error fatal) throw fatal;
                throw stop((Exception) failed.getCause());
            } catch (IOException | RuntimeException error) {
                throw stop(error);
            } finally {
                // Interrupt dependent workers before close() waits for their files to be closed.
                pool.shutdownNow();
            }
        }
    }

    // Issuing a new job and registering the first failure share one lock.
    private synchronized void submit(ExecutorCompletionService<Block.Prepared> completions, Worker worker, Block block) {
        checkRunning();
        completions.submit(() -> {
            checkRunning();
            try {
                return worker.play(block);
            } catch (IOException | RuntimeException error) {
                throw stop(error);
            }
        });
    }

    private synchronized SimulationException stop(Exception error) {
        if (failure == null) failure = SimulationException.failure(error);
        return failure;
    }

    private void checkRunning() {
        if (failure != null) throw failure;
        SimulationException.checkInterrupted();
    }
}
