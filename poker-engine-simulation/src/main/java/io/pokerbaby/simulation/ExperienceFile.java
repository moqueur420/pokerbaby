package io.pokerbaby.simulation;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** One unpublished file per block. Only completed hands are appended, in unit order. */
final class ExperienceFile implements AutoCloseable {
    static final String NAME = "experience.ndjson";
    private static final int BUFFER_LIMIT = 64 * 1024;
    private final Path directory;
    private final ExperienceSink sink;
    private final OutputStream output;
    private final Map<Long, Pending> pending = new HashMap<>();
    private long decisions;
    private long hands;

    ExperienceFile(Path directory, long block, ExperienceSink.Factory factory, MessageDigest digest) throws IOException {
        this.directory = directory;
        output = new DigestOutputStream(new BufferedOutputStream(
                Files.newOutputStream(directory.resolve(NAME), CREATE_NEW)), digest);
        try {
            sink = Objects.requireNonNull(factory.opener().open(block));
        } catch (IOException | RuntimeException error) {
            output.close();
            throw failure("open", error, null, null);
        }
    }

    void decision(DecisionSample sample) {
        try {
            byte[] line = Json.recordBytes(sink.decision(sample));
            pending.computeIfAbsent(sample.unit(), Pending::new).add(line);
            decisions++;
        } catch (IOException | RuntimeException error) {
            throw failure("decision", error, sample, null);
        }
    }

    void end(HandEnd end, int actions) {
        try {
            var records = pending.remove(end.unit());
            if ((records == null ? 0 : records.size) != actions) throw new IOException("Wrong action count");
            if (records != null) records.copyToOutput();
            output.write(Json.recordBytes(sink.handEnd(end)));
            hands++;
        } catch (IOException | RuntimeException error) {
            throw failure("hand end", error, null, end);
        }
    }

    void check(Summary totals) {
        if (!pending.isEmpty() || hands != totals.hands || decisions != totals.decisions) {
            throw failure("record count", null, null, null);
        }
    }

    @Override public void close() {
        try (output; sink) {
            // Both are closed even after a failed callback.
        } catch (IOException | RuntimeException error) {
            throw failure("close", error, null, null);
        }
    }

    // Do not put an application exception message, JSON line or observation in diagnostics.
    private static SimulationException failure(String stage, Throwable error, DecisionSample sample, HandEnd end) {
        int code = Thread.currentThread().isInterrupted() ? 130 : 5;
        String message = "Experience " + stage + " failed";
        if (sample != null) {
            return new SimulationException(code, message, error, sample.unit(), sample.leg(), sample.handIndex(),
                    sample.decisionIndex(), sample.player(), sample.descriptor().agentId());
        }
        if (end != null) return new SimulationException(code, message, error, end.unit(), end.leg(), end.handIndex(),
                null, null, null);
        return new SimulationException(code, message, error);
    }

    // Independent tables can finish out of order. Never retain their observations.
    // Once a hand exceeds the memory budget, append chunks in the same staging directory.
    private final class Pending {
        private final long unit;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private int size;
        private Path spill;

        Pending(long unit) {
            this.unit = unit;
        }

        void add(byte[] line) throws IOException {
            if (line.length > BUFFER_LIMIT - bytes.size()) {
                if (spill == null) spill = Files.createTempFile(directory, ".samples-" + unit + "-", ".tmp");
                try (var file = Files.newOutputStream(spill, APPEND)) {
                    bytes.writeTo(file);
                    bytes.reset();
                    file.write(line);
                }
            } else {
                bytes.writeBytes(line);
            }
            size++;
        }

        void copyToOutput() throws IOException {
            if (spill != null) {
                Files.copy(spill, output);
                Files.delete(spill);
            }
            bytes.writeTo(output);
        }
    }
}
