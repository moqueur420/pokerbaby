package io.pokerbaby.simulation;

import io.pokerbaby.engine.HandReplayer;
import io.pokerbaby.engine.json.HandHistoryJson;
import io.pokerbaby.engine.json.HistoryFormatException;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** Command-line entry point for the simulation distribution. */
public final class SimulationCli {
    private SimulationCli() {}

    /**
     * Executes a command. Diagnostics use stderr and the application exit codes from section 16.
     * @param args command and named options
     */
    public static void main(String[] args) {
        int status = execute(args, System.out, System.err);
        if (status != 0) System.exit(status);
    }

    static int execute(String[] args, PrintStream out, PrintStream err) {
        try {
            if (args.length != 3 || !args[0].equals("verify") || !args[1].equals("--input") || args[2].isBlank()) {
                throw new IllegalArgumentException("Usage: verify --input FILE");
            }
            verify(Path.of(args[2]), out);
            if (out.checkError()) throw new IOException("Cannot write to stdout");
            return 0;
        } catch (SimulationException error) {
            err.println(error.getMessage());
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

    private static void verify(Path file, PrintStream out) throws IOException {
        var history = HandHistoryJson.readCompleted(Files.readAllBytes(file));
        var replay = HandReplayer.replay(history);
        out.println("handId=" + history.header().meta().handId() + " events=" + history.events().size()
                + " stacks=" + replay.lastSnapshot().stacks() + " outcomeVerified=" + replay.outcomeVerified());
    }
}
