package io.pokerbaby.simulation;

import io.pokerbaby.agents.ModelAdapter;
import io.pokerbaby.agents.ModelOutput;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

/** Run-wide table budget and single evaluation channel shared by block owners. */
final class BatchService implements AutoCloseable {
    private final BatchOptions options;
    private final Semaphore slots;
    private final int width;
    private final ExecutorService service = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("pokerbaby-evaluator").factory());
    private final ReentrantLock channel = new ReentrantLock(true);
    private final ArrayDeque<Pending> waiting = new ArrayDeque<>();
    private SimulationException stopped;

    BatchService(BatchOptions options, RunConfig config) {
        this.options = options;
        int workers = (int) Math.min(config.threads(), Math.ceilDiv(config.units(), config.blockSize()));
        width = Math.min(Math.min(config.blockSize(), options.batchSize()),
                Math.ceilDiv(options.maxTables(), workers));
        slots = new Semaphore(options.maxTables(), true);
    }

    int acquire(long count) {
        int tables = (int) Math.min(width, count);
        try {
            slots.acquire(tables);
            return tables;
        } catch (InterruptedException error) {
            throw interrupted(error);
        }
    }

    void release(int tables) {
        slots.release(tables);
    }

    boolean full(int ready, long firstReady) {
        return ready >= options.batchSize() || ready > 0 && System.nanoTime() - firstReady >= options.collectNanos();
    }

    // Only the owning worker can apply actions. The shared channel can validate answers
    // for several workers at once, but it never advances another worker's table.
    void advance(List<HandStepper> tables) {
        var local = tables.stream().map(Pending::new).toList();
        synchronized (waiting) {
            waiting.addAll(local);
        }
        try {
            channel.lockInterruptibly();
            try {
                if (stopped != null) throw stopped;
                while (local.stream().anyMatch(row -> row.output == null)) {
                    SimulationException.checkInterrupted();
                    evaluate(takeCompatible());
                }
            } catch (SimulationException error) {
                stopped = error;
                throw error;
            } finally {
                channel.unlock();
            }
        } catch (InterruptedException cancelled) {
            throw interrupted(cancelled);
        }
        for (var row : local) {
            SimulationException.checkInterrupted();
            row.table.respond(row.request.requestId(), row.output);
        }
    }

    private List<Pending> takeCompatible() {
        var batch = new ArrayList<Pending>();
        synchronized (waiting) {
            var descriptor = waiting.getFirst().request.input().descriptor();
            for (var rows = waiting.iterator(); rows.hasNext() && batch.size() < options.batchSize();) {
                var row = rows.next();
                if (descriptor.equals(row.request.input().descriptor())) {
                    rows.remove();
                    batch.add(row);
                }
            }
        }
        // At most one open request per unit, including during a match or a pair.
        batch.sort(Comparator.comparingLong(row -> row.table.unit()));
        return batch;
    }

    private void evaluate(List<Pending> batch) {
        var first = batch.getFirst().table;
        var requests = batch.stream().map(row -> row.request).toList();
        var evaluator = options.evaluator();
        long started = System.nanoTime();
        long deadline = TimeUnit.MILLISECONDS.toNanos(options.timeoutMillis());
        var task = service.submit(() -> List.copyOf(evaluator.evaluate(requests)));
        List<BatchEvaluator.Reply> replies;
        try {
            replies = task.get(deadline - (System.nanoTime() - started), TimeUnit.NANOSECONDS);
            if (System.nanoTime() - started > deadline) throw new TimeoutException();
        } catch (InterruptedException cancelled) {
            throw interrupted(cancelled);
        } catch (TimeoutException expired) {
            throw first.evaluationFailure("Batch evaluation timed out", expired);
        } catch (ExecutionException failed) {
            throw first.evaluationFailure("Batch evaluator failed", failed.getCause());
        } finally {
            task.cancel(true);
        }

        var byKey = new IdentityHashMap<HandStepper.RequestId, BatchEvaluator.Reply>();
        for (var reply : replies) {
            if (byKey.put(reply.requestId(), reply) != null) {
                throw first.evaluationFailure("Batch contains duplicate requestId", null);
            }
        }
        if (replies.size() != batch.size()) throw first.evaluationFailure("Batch size mismatch", null);
        for (var row : batch) {
            var reply = byKey.get(row.request.requestId());
            if (reply == null) throw first.evaluationFailure("Batch contains stale or unknown requestId", null);
            var input = row.request.input();
            try {
                new ModelAdapter(input.descriptor()).validate(input, reply.output());
            } catch (RuntimeException error) {
                throw row.table.evaluationFailure("Invalid batch response for position: " + error.getMessage(), error);
            }
        }
        // Make the group visible only after checking every index, mask, version and estimate.
        for (var row : batch) row.output = byKey.get(row.request.requestId()).output();
    }

    private static SimulationException interrupted(InterruptedException error) {
        Thread.currentThread().interrupt();
        return new SimulationException(130, "Interrupted during batch evaluation", error);
    }

    @Override public void close() {
        // A non-cooperative evaluator must never keep the caller waiting or retain a table.
        service.shutdownNow();
        waiting.clear();
    }

    private static final class Pending {
        final HandStepper table;
        final HandStepper.Evaluation request;
        ModelOutput output;

        Pending(HandStepper table) {
            this.table = table;
            this.request = (HandStepper.Evaluation) table.current();
        }
    }
}
