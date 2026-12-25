package io.pokerbaby.simulation;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

/** Files belonging to one run. Only the coordinator writes final results. */
final class RunFiles {
    private RunFiles() {}

    static void reserve(Path dir) throws IOException {
        try {
            Files.createDirectories(dir);
            try (var entries = Files.list(dir)) {
                if (entries.findAny().isPresent()) throw occupied(dir);
            }
            // Two invocations can both observe an empty directory. Only one can create this file.
            Files.createFile(dir.resolve("manifest.json"));
        } catch (FileAlreadyExistsException ex) {
            throw occupied(dir);
        }
    }

    private static SimulationException occupied(Path dir) {
        return new SimulationException(2, "Output directory is occupied: " + dir, null);
    }

    static byte[] json(Object fields) {
        return (Json.encode(fields) + "\n").getBytes(UTF_8);
    }

    static void sync(Path path) throws IOException {
        try (var file = FileChannel.open(path, WRITE)) {
            file.force(true);
        }
    }

    @FunctionalInterface
    interface Move {
        void attempt() throws IOException;
    }

    // Windows can deny a directory rename while a reader briefly holds a child file.
    // Retry only that specific error and keep the atomic move on every attempt.
    static void moveWithRetry(Move move) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try {
                move.attempt();
                return;
            } catch (AccessDeniedException denied) {
                if (attempt == 6) throw denied;
                try {
                    Thread.sleep(10L << attempt);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    throw new SimulationException(130, "Interrupted", stopped);
                }
            }
        }
    }

    static void write(Path target, byte[] bytes) throws IOException {
        Path tmp = Files.createTempFile(target.getParent(), ".write-", ".tmp");
        try {
            Files.write(tmp, bytes);
            sync(tmp);
            moveWithRetry(() -> Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
