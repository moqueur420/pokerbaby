package io.pokerbaby.web;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Random;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SessionStoreTest {
    private static final Duration IDLE = Duration.ofMinutes(30);
    private final TestClock clock = new TestClock();

    private static final class TestClock extends Clock {
        private Instant now = Instant.EPOCH;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }

    private SessionStore store(int limit) {
        return new SessionStore(clock, new SessionStore.Settings(limit, IDLE, Duration.ofMinutes(1)),
                () -> new GameSession(new Random(42), new Random(7)));
    }

    private static String open(SessionStore store) {
        try (var request = store.acquire(null, true)) {
            request.succeeded();
            return request.newCookie();
        }
    }

    @Test
    void exactTimeoutAndOnlySuccessfulRequestsRefreshIt() {
        try (var store = store(2)) {
            String first = open(store);
            String second = open(store);
            clock.now = clock.now.plus(IDLE).minusMillis(1);
            try (var request = store.acquire(first, false)) {
                assertNull(request.newCookie());
                request.succeeded();
            }
            try (var failed = store.acquire(second, false)) {
                assertNotNull(failed.session());
            }
            clock.now = clock.now.plusMillis(1);
            assertEquals("SESSION_LOST", assertThrows(TableConflict.class,
                    () -> store.acquire(second, false)).code);
            try (var request = store.acquire(first, false)) {
                assertNotNull(request.session());
            }
            clock.now = clock.now.plus(IDLE);
            assertNotEquals(first, open(store));
            assertThrows(TableConflict.class, () -> store.acquire(first, false));
        }
    }

    @Test
    void cleanupCannotRemoveAnActiveSession() throws Exception {
        try (var store = store(1); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            String id = open(store);
            var barrier = new CyclicBarrier(2);
            var task = pool.submit(() -> {
                try (var request = store.acquire(id, false)) {
                    barrier.await();
                    barrier.await();
                    request.succeeded();
                    return request.session();
                }
            });
            barrier.await();
            try {
                clock.now = clock.now.plus(IDLE);
                store.cleanup();
                assertThrows(SessionStore.Full.class, () -> open(store));
            } finally {
                barrier.await();
            }
            var previous = task.get();
            try (var lease = store.acquire(id, false)) {
                assertSame(previous, lease.session());
            }
            clock.now = clock.now.plus(IDLE);
            assertNotEquals(id, open(store));
        }
    }

    @Test
    void oneSlotAdmitsOneConcurrentOpening() throws Exception {
        try (var store = store(1); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var barrier = new CyclicBarrier(2);
            java.util.concurrent.Callable<Boolean> attempt = () -> {
                barrier.await();
                try {
                    open(store);
                    return true;
                } catch (SessionStore.Full full) {
                    return false;
                }
            };
            var first = pool.submit(attempt);
            var second = pool.submit(attempt);
            assertNotEquals(first.get(), second.get());
        }
    }

    @Test
    void invalidConfigurationIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new SessionStore.Settings(0, IDLE, IDLE));
        assertThrows(IllegalArgumentException.class, () -> new SessionStore.Settings(1, Duration.ZERO, IDLE));
        assertThrows(IllegalArgumentException.class, () -> new SessionStore.Settings(1, IDLE, IDLE.negated()));
    }
}
