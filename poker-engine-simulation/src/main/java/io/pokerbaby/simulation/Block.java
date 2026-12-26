package io.pokerbaby.simulation;

import io.pokerbaby.engine.json.HandHistoryJson;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** A contiguous interval of whole units, owned by a single worker. */
record Block(long number, long from, long to) {
    static Block at(RunConfig config, long number) {
        long from = Math.multiplyExact(number, config.blockSize());
        if (from < 0 || from >= config.units()) throw new IllegalArgumentException("Invalid block: " + number);
        long to = Math.min(config.units(), Math.addExact(from, config.blockSize()));
        return new Block(number, from, to);
    }

    Path staging(Path directory) {
        return directory.resolve("blocks").resolve(".work-" + number);
    }

    Prepared play(RunConfig config, UnitPlayer player, Path directory) throws IOException {
        return play(config, player, directory, null, null);
    }

    Prepared play(RunConfig config, UnitPlayer player, Path directory, BatchService batches,
                  ExperienceSink.Factory factory) throws IOException {
        SimulationException.checkInterrupted();
        Path temp = Files.createDirectory(staging(directory));
        var totals = new Summary();
        var handDigest = Pb1.sha256();
        var hashDigest = Pb1.sha256();
        var historyDigest = Pb1.sha256();
        var experienceDigest = factory == null ? null : Pb1.sha256();
        boolean export = !config.history().equals("none");
        try (var hashes = new DigestOutputStream(open(temp, "hashes.bin"), hashDigest);
             var histories = new DigestOutputStream(export ? open(temp, "hands.ndjson") : OutputStream.nullOutputStream(),
                     historyDigest);
             var experience = factory == null ? null : new ExperienceFile(temp, number, factory, experienceDigest)) {
            UnitPlayer.Output output = (unit, history) -> {
                byte[] bytes = HandHistoryJson.write(history);
                hashes.write(handDigest.digest(bytes));
                if (config.export(unit)) {
                    histories.write(bytes);
                    histories.write('\n');
                }
            };
            player.recording(experience).play(from, to, totals, output, batches);
            if (experience != null) experience.check(totals);
        }
        totals.validate(config, to - from);
        byte[] summary = RunFiles.json(totals.fields());
        Files.write(temp.resolve("summary.json"), summary, CREATE_NEW);
        var parts = new LinkedHashMap<String, Part>();
        parts.put("hashes.bin", new Part(Math.multiplyExact(totals.hands, 32), hex(hashDigest.digest())));
        parts.put("summary.json", new Part(summary.length, hex(Pb1.sha256().digest(summary))));
        if (export) {
            parts.put("hands.ndjson", new Part(Files.size(temp.resolve("hands.ndjson")), hex(historyDigest.digest())));
        }
        if (experienceDigest != null) {
            parts.put(ExperienceFile.NAME, new Part(Files.size(temp.resolve(ExperienceFile.NAME)),
                    hex(experienceDigest.digest())));
        }
        for (String file : parts.keySet()) RunFiles.sync(temp.resolve(file));
        return new Prepared(this, totals, parts);
    }

    private static OutputStream open(Path directory, String file) throws IOException {
        return new BufferedOutputStream(Files.newOutputStream(directory.resolve(file), CREATE_NEW));
    }

    static String hex(byte[] digest) {
        return HexFormat.of().formatHex(digest);
    }

    record Prepared(Block block, Summary totals, Map<String, Part> parts) {
        Map<String, Object> metadata() {
            var fields = new LinkedHashMap<String, Object>();
            fields.put("block", block.number);
            fields.put("from", block.from);
            fields.put("to", block.to);
            fields.put("hands", totals.hands);
            var files = new LinkedHashMap<String, Object>();
            parts.forEach((name, part) -> {
                var info = new LinkedHashMap<String, Object>();
                info.put("bytes", part.bytes);
                info.put("sha256", part.sha256);
                files.put(name, info);
            });
            fields.put("files", files);
            return fields;
        }
    }

    record Part(long bytes, String sha256) {
        void copyChecked(Path source, OutputStream target) throws IOException {
            if (!Files.isRegularFile(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Missing part: " + source.getFileName());
            }
            var digest = Pb1.sha256();
            long copied = 0;
            try (var input = new DigestInputStream(Files.newInputStream(source), digest)) {
                byte[] buffer = new byte[16384];
                for (int n; (n = input.read(buffer)) != -1;) {
                    SimulationException.checkInterrupted();
                    try {
                        target.write(buffer, 0, n);
                    } catch (IOException error) {
                        throw SimulationException.io(error);
                    }
                    copied += n;
                }
            }
            if (copied != bytes || !sha256.equals(hex(digest.digest()))) {
                throw new SimulationException(4, "Checksum mismatch: " + source.getFileName(), null);
            }
        }
    }
}
