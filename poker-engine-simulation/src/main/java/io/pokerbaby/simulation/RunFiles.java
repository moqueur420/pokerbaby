package io.pokerbaby.simulation;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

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

    static void write(Path target, byte[] bytes) throws IOException {
        Path tmp = Files.createTempFile(target.getParent(), ".write-", ".tmp");
        try {
            Files.write(tmp, bytes);
            Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
