package io.pokerbaby.web;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** A lease pins its session while a request is executing, without locking unrelated games. */
final class SessionStore implements AutoCloseable {
    record Settings(int maxSessions, Duration idleTimeout, Duration cleanupInterval) {
        Settings {
            if (maxSessions <= 0 || !idleTimeout.isPositive() || !cleanupInterval.isPositive()) {
                throw new IllegalArgumentException("Positive session limits and intervals required");
            }
        }

        static Settings configured() {
            return new Settings(Integer.parseInt(System.getProperty("pokerbaby.maxSessions", "100")),
                    Duration.parse(System.getProperty("pokerbaby.idleTimeout", "PT30M")),
                    Duration.parse(System.getProperty("pokerbaby.cleanupInterval", "PT1M")));
        }
    }

    static final class Full extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static final class Entry {
        final GameSession session;
        Instant lastSuccess;
        int active;

        Entry(GameSession session) {
            this.session = session;
        }
    }

    private final Map<String, Entry> entries = new HashMap<>();
    private final Clock clock;
    private final Settings settings;
    private final Supplier<GameSession> factory;
    private final ScheduledExecutorService cleaner = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("pokerbaby-session-cleanup").factory());

    SessionStore(Clock clock, Settings settings, Supplier<GameSession> factory) {
        this.clock = clock;
        this.settings = settings;
        this.factory = factory;
        long delay = settings.cleanupInterval().toNanos();
        cleaner.scheduleWithFixedDelay(this::cleanup, delay, delay, TimeUnit.NANOSECONDS);
    }

    synchronized Lease acquire(String cookie, boolean open) {
        Entry entry = entries.get(cookie);
        if (entry != null && expired(entry, clock.instant())) {
            entries.remove(cookie);
            entry = null;
        }
        boolean created = entry == null;
        if (created) {
            if (!open) throw new TableConflict("SESSION_LOST", "Сессия истекла. Выберите ход заново.");
            if (entries.size() >= settings.maxSessions()) {
                cleanup();
                if (entries.size() >= settings.maxSessions()) throw new Full();
            }
            cookie = UUID.randomUUID().toString();
            entry = new Entry(factory.get());
            entries.put(cookie, entry);
        }
        entry.active++;
        return new Lease(cookie, entry, created);
    }

    private boolean expired(Entry entry, Instant now) {
        return entry.active == 0 && (entry.lastSuccess == null
                || Duration.between(entry.lastSuccess, now).compareTo(settings.idleTimeout()) >= 0);
    }

    synchronized void cleanup() {
        Instant now = clock.instant();
        entries.values().removeIf(entry -> expired(entry, now));
    }

    final class Lease implements AutoCloseable {
        private final String id;
        private final Entry entry;
        private final boolean created;
        private boolean success;
        private boolean closed;

        private Lease(String id, Entry entry, boolean created) {
            this.id = id;
            this.entry = entry;
            this.created = created;
        }

        String newCookie() {
            return created ? id : null;
        }

        GameSession session() {
            return entry.session;
        }

        void succeeded() {
            success = true;
        }

        @Override
        public void close() {
            synchronized (SessionStore.this) {
                if (closed) return;
                closed = true;
                entry.active--;
                if (success) entry.lastSuccess = clock.instant();
                if (entry.active == 0 && entry.lastSuccess == null) entries.remove(id, entry);
            }
        }
    }

    @Override
    public void close() {
        cleaner.shutdownNow();
        cleaner.close();
        synchronized (this) {
            entries.clear();
        }
    }
}
