package io.pokerbaby.simulation;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** The only publication boundary. Validate the entire prefix before playing any new unit. */
record Checkpoint(long nextBlock, Summary totals, Map<String, Object> lastBlock) {
    static Checkpoint parse(RunConfig config, Map<String, Object> saved) {
        long next = Json.number(saved, "nextBlock");
        if (next < 0 || next > Math.ceilDiv(config.units(), config.blockSize())) {
            throw new IllegalArgumentException("nextBlock");
        }
        var totals = Summary.from(Json.fields(saved.get("summary"), "summary"));
        if (!saved.containsKey("lastBlock") || (next == 0) != (saved.get("lastBlock") == null)) {
            throw new IllegalArgumentException("lastBlock");
        }
        return new Checkpoint(next, totals, next == 0 ? null : Json.fields(saved.get("lastBlock"), "lastBlock"));
    }

    static Map<String, Object> link(long number, byte[] metadata) {
        var reference = new LinkedHashMap<String, Object>();
        reference.put("file", "blocks/" + number + "/block.json");
        reference.put("sha256", Block.hex(Pb1.sha256().digest(metadata)));
        return reference;
    }

    static Set<String> names(RunConfig config, boolean experience) {
        var names = new HashSet<>(Set.of("hashes.bin", "summary.json"));
        if (!config.history().equals("none")) names.add("hands.ndjson");
        if (experience) names.add(ExperienceFile.NAME);
        return names;
    }

    void verify(Path directory, RunManifest manifest) {
        scan(directory, manifest, OutputStream.nullOutputStream(), OutputStream.nullOutputStream());
    }

    // Follow fixed, locally derived paths. Never open a path taken from untrusted metadata.
    void scan(Path directory, RunManifest manifest, OutputStream hashes, OutputStream histories) {
        RunConfig config = manifest.config();
        var expectedNames = names(config, manifest.collectsExperience());
        var blocks = directory.resolve("blocks");
        if (!Files.isDirectory(blocks, NOFOLLOW_LINKS)) throw corrupt(0, "missing blocks", null);
        var sum = new Summary();
        Map<String, Object> previous = null;
        for (long number = 0; number < nextBlock; number++) {
            SimulationException.checkInterrupted();
            var block = Block.at(config, number);
            var dir = blocks.resolve(Long.toString(number));
            try {
                if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) throw new IOException("Missing block");
                byte[] bytes = RunFiles.read(dir.resolve("block.json"));
                var metadata = Json.parse(bytes);
                if (Json.number(metadata, "block") != number || Json.number(metadata, "from") != block.from()
                        || Json.number(metadata, "to") != block.to() || !metadata.containsKey("previous")) {
                    throw new IllegalArgumentException("block boundaries");
                }
                if (!Objects.equals(previous, metadata.get("previous"))) {
                    throw new IllegalArgumentException("previous link to block " + (number - 1));
                }
                var files = Json.fields(metadata.get("files"), "files");
                if (!files.keySet().equals(expectedNames)) throw new IllegalArgumentException("files");
                var partial = Summary.from(Json.parse(RunFiles.read(dir.resolve("summary.json"))));
                partial.validate(config, block.to() - block.from());
                if (Json.number(metadata, "hands") != partial.hands) throw new IllegalArgumentException("hands");
                for (String file : expectedNames) {
                    var fields = Json.fields(files.get(file), file);
                    var part = new Block.Part(Json.number(fields, "bytes"), Json.string(fields, "sha256"));
                    if (file.equals("hashes.bin") && part.bytes() != 32L * partial.hands) {
                        throw new IllegalArgumentException("hashes.bin length");
                    }
                    var destination = switch (file) {
                        case "hashes.bin" -> hashes;
                        case "hands.ndjson" -> histories;
                        default -> OutputStream.nullOutputStream();
                    };
                    part.copyChecked(dir.resolve(file), destination);
                }
                previous = link(number, bytes);
                sum.merge(partial);
            } catch (IOException | RuntimeException error) {
                SimulationException.checkInterrupted();
                if (error instanceof SimulationException failure && failure.code() != 4) throw failure;
                throw corrupt(number, error.getMessage(), error);
            }
        }
        if (!Objects.equals(previous, lastBlock)) throw corrupt(nextBlock - 1, "lastBlock", null);
        if (!sum.fields().equals(totals.fields())) throw corrupt(Math.max(0, nextBlock - 1), "summary", null);
        sum.validate(config, Math.min(config.units(), nextBlock * config.blockSize()));
    }

    private static SimulationException corrupt(long block, String reason, Throwable error) {
        return new SimulationException(4, "CHECKPOINT_CORRUPT block=" + block + ": " + reason, error);
    }
}
