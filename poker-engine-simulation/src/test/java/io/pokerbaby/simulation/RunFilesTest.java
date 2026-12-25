package io.pokerbaby.simulation;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RunFilesTest {
    @Test
    void transientWindowsReaderLockDoesNotForceANonAtomicMove() throws IOException {
        var attempts = new AtomicInteger();
        RunFiles.moveWithRetry(() -> {
            if (attempts.incrementAndGet() <= 2) throw new AccessDeniedException("locked");
        });
        assertEquals(3, attempts.get());
        attempts.set(0);
        assertThrows(AtomicMoveNotSupportedException.class, () -> RunFiles.moveWithRetry(() -> {
            attempts.incrementAndGet();
            throw new AtomicMoveNotSupportedException("a", "b", "atomic replacement required");
        }));
        assertEquals(1, attempts.get());
    }

    @Test
    void permanentDenialAndCancellationRemainErrors() {
        var attempts = new AtomicInteger();
        assertThrows(AccessDeniedException.class, () -> RunFiles.moveWithRetry(() -> {
            attempts.incrementAndGet();
            throw new AccessDeniedException("blocked");
        }));
        assertEquals(7, attempts.get());
        try {
            var failure = assertThrows(SimulationException.class, () -> RunFiles.moveWithRetry(() -> {
                Thread.currentThread().interrupt();
                throw new AccessDeniedException("blocked");
            }));
            assertEquals(130, failure.code());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
