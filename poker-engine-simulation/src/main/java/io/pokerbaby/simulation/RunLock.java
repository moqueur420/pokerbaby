package io.pokerbaby.simulation;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;

/**
 * The lock file is never renamed or removed. Its OS lock is released on close
 * or process death, even if the last manifest still says RUNNING.
 */
final class RunLock implements AutoCloseable {
    private final FileChannel channel;

    private RunLock(FileChannel channel) {
        this.channel = channel;
    }

    static RunLock acquire(Path dir, boolean create) throws IOException {
        var path = dir.resolve(".run.lock");
        FileChannel channel;
        try {
            if (create) {
                Files.createDirectories(dir);
                try (var entries = Files.list(dir)) {
                    if (entries.findAny().isPresent()) throw occupied(dir);
                }
                channel = FileChannel.open(path, WRITE, CREATE_NEW);
            } else {
                channel = FileChannel.open(path, WRITE, LinkOption.NOFOLLOW_LINKS);
            }
        } catch (FileAlreadyExistsException exists) {
            throw occupied(dir);
        }
        try {
            if (channel.tryLock() == null) throw occupied(dir);
            return new RunLock(channel);
        } catch (IOException | RuntimeException error) {
            channel.close();
            if (error instanceof OverlappingFileLockException) throw occupied(dir);
            throw error;
        }
    }

    private static SimulationException occupied(Path dir) {
        return new SimulationException(2, "Output directory is occupied: " + dir, null);
    }

    @Override public void close() throws IOException {
        channel.close();
    }
}
