package io.pokerbaby.simulation;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

/** Files belonging to one run. Only the coordinator writes final results. */
final class RunFiles {
    private RunFiles() {}

    // Only delete simulator-owned files and refuse to traverse links or user subdirectories.
    static void discardTail(Path dir, long nextBlock, boolean resume) throws IOException {
        Path blocks = dir.resolve("blocks");
        if (!Files.isDirectory(blocks, NOFOLLOW_LINKS)) throw new IOException("Missing blocks directory");
        try (var entries = Files.newDirectoryStream(blocks)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                boolean staging = name.startsWith(".work-");
                if (!resume && !staging) continue;
                String digits = staging ? name.substring(6) : name;
                if (!digits.matches("0|[1-9][0-9]{0,17}")) continue;
                if (!staging && Long.parseLong(digits) < nextBlock) continue;
                if (!Files.isDirectory(entry, NOFOLLOW_LINKS)) throw new IOException("Unexpected block: " + name);
                try (var children = Files.newDirectoryStream(entry)) {
                    for (Path file : children) {
                        String part = file.getFileName().toString();
                        if (!Set.of("hashes.bin", "summary.json", "hands.ndjson", "block.json",
                                ExperienceFile.NAME).contains(part) && !temporary(part)) continue;
                        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw new IOException("Unexpected part: " + part);
                        Files.delete(file);
                    }
                }
                moveWithRetry(() -> Files.delete(entry));
            }
        }
        if (resume) {
            try (var files = Files.newDirectoryStream(dir, ".write-*.tmp")) {
                for (Path file : files) {
                    if (temporary(file.getFileName().toString()) && Files.isRegularFile(file, NOFOLLOW_LINKS)) {
                        Files.delete(file);
                    }
                }
            }
            Files.deleteIfExists(dir.resolve(".hands.tmp"));
        }
    }

    private static boolean temporary(String name) {
        return name.matches("[.](write-|samples-[0-9]+-)[0-9]+[.]tmp");
    }

    static byte[] read(Path file) throws IOException {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw new IOException("Missing file: " + file.getFileName());
        return Files.readAllBytes(file);
    }

    static void publish(Path temporary, Path target) throws IOException {
        sync(temporary);
        moveWithRetry(() -> Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING));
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
            publish(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
