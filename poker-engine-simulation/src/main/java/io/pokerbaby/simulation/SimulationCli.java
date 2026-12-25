package io.pokerbaby.simulation;

import io.pokerbaby.engine.HandReplayer;
import io.pokerbaby.engine.json.HandHistoryJson;
import io.pokerbaby.engine.json.HistoryFormatException;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

/** Command-line entry point for the simulation distribution. */
public final class SimulationCli {
    private SimulationCli() {}

    /**
     * Executes a command. Diagnostics use stderr and the application exit codes from section 16.
     * @param args command and named options
     */
    public static void main(String[] args) {
        Thread controller = Thread.currentThread();
        var finished = new CountDownLatch(1);
        var interrupt = Thread.ofPlatform().name("pokerbaby-interrupt").unstarted(() -> {
            controller.interrupt();
            try {
                finished.await();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        });
        Runtime.getRuntime().addShutdownHook(interrupt);
        int status;
        try {
            status = execute(args, System.out, System.err);
        } finally {
            finished.countDown();
            try {
                Runtime.getRuntime().removeShutdownHook(interrupt);
            } catch (IllegalStateException shuttingDown) {
                // A termination signal already started the hook.
            }
        }
        if (status != 0) System.exit(status);
    }

    static int execute(String[] args, PrintStream out, PrintStream err) {
        try {
            if (args.length == 0) throw usage();
            switch (args[0]) {
                case "run" -> {
                    var opts = options(args, Set.of("--config", "--out"));
                    report(SimulationRunner.run(Path.of(opts.get("--config")), Path.of(opts.get("--out"))), out);
                }
                case "resume" -> {
                    var opts = options(args, args.length == 3 ? Set.of("--out") : Set.of("--out", "--threads"));
                    Path directory = Path.of(opts.get("--out"));
                    if (opts.containsKey("--threads")) {
                        long threads = RunConfig.decimal(opts.get("--threads"), "threads");
                        if (threads < 1 || threads > 256) throw new IllegalArgumentException("Invalid threads");
                        report(SimulationRunner.resume(directory, (int) threads), out);
                    } else {
                        report(SimulationRunner.resume(directory), out);
                    }
                }
                case "reproduce" -> {
                    var opts = options(args, Set.of("--out", "--unit"));
                    long unit = RunConfig.decimal(opts.get("--unit"), "unit");
                    SimulationRunner.reproduce(Path.of(opts.get("--out")), unit, out);
                }
                case "verify" -> verify(Path.of(options(args, Set.of("--input")).get("--input")), out);
                default -> throw usage();
            }
            if (out.checkError()) throw new IOException("Cannot write to stdout");
            return 0;
        } catch (SimulationException error) {
            err.println(error.description());
            return error.code();
        } catch (HistoryFormatException error) {
            err.println(error.getMessage());
            return 4;
        } catch (IllegalArgumentException error) {
            err.println(error.getMessage());
            return 2;
        } catch (IOException error) {
            var failure = SimulationException.io(error);
            err.println(failure.getMessage());
            return failure.code();
        }
    }

    private static void report(SimulationRunner.Result result, PrintStream out) {
        out.println("units=" + result.units() + " hands=" + result.hands() + " decisions="
                + result.decisions() + " results.sha256=" + result.resultsSha256());
    }

    private static Map<String, String> options(String[] args, Set<String> names) {
        if (args.length != 1 + names.size() * 2) throw usage();
        var values = new HashMap<String, String>();
        for (int i = 1; i < args.length; i += 2) {
            String name = args[i];
            String value = args[i + 1];
            if (!names.contains(name) || value.isBlank() || value.startsWith("--")
                    || values.putIfAbsent(name, value) != null) {
                throw usage();
            }
        }
        return values;
    }

    private static IllegalArgumentException usage() {
        return new IllegalArgumentException("Usage: run --config FILE --out DIR | resume --out DIR [--threads N]"
                + " | reproduce --out DIR --unit K | verify --input FILE");
    }

    private static void verify(Path file, PrintStream out) throws IOException {
        var history = HandHistoryJson.readCompleted(Files.readAllBytes(file));
        var replay = HandReplayer.replay(history);
        out.println("handId=" + history.header().meta().handId() + " events=" + history.events().size()
                + " stacks=" + replay.lastSnapshot().stacks() + " outcomeVerified=" + replay.outcomeVerified());
    }
}
