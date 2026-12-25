package io.pokerbaby.simulation;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** The coordinator alone appends to these streams. Failed runs never publish partial histories. */
final class RunOutput implements AutoCloseable {
    private final RunConfig config;
    private final Path directory;
    private final Summary totals = new Summary();
    private final DigestOutputStream hashes = new DigestOutputStream(OutputStream.nullOutputStream(), Pb1.sha256());
    private final Path temporaryHistory;
    private final OutputStream histories;
    private final RunManifest manifest;
    private long nextBlock;
    private Map<String, Object> lastBlock;

    RunOutput(RunConfig config, Path directory, RunManifest manifest) throws IOException {
        this.manifest = manifest;
        this.config = config;
        this.directory = directory;
        Files.createDirectory(directory.resolve("blocks"));
        manifest.checkpoint(0, totals, null);
        temporaryHistory = directory.resolve(".hands.tmp");
        histories = config.history().equals("none") ? OutputStream.nullOutputStream()
                : new BufferedOutputStream(Files.newOutputStream(temporaryHistory, CREATE_NEW));
    }

    void accept(Block.Prepared prepared) throws IOException {
        SimulationException.checkInterrupted();
        Block block = Block.at(config, nextBlock);
        if (!block.equals(prepared.block()) || block.from() != totals.units) {
            throw new SimulationException(4, "Unexpected block: " + prepared.block().number(), null);
        }
        prepared.totals().validate(config, block.to() - block.from());
        var names = new HashSet<>(Set.of("hashes.bin", "summary.json"));
        if (!config.history().equals("none")) names.add("hands.ndjson");
        if (manifest.collectsExperience()) names.add(ExperienceFile.NAME);
        if (!prepared.parts().keySet().equals(names)
                || prepared.parts().get("hashes.bin").bytes() != 32L * prepared.totals().hands) {
            throw new SimulationException(4, "Invalid block files: " + nextBlock, null);
        }
        Path source = block.staging(directory);
        for (var entry : prepared.parts().entrySet()) {
            OutputStream destination = switch (entry.getKey()) {
                case "hashes.bin" -> hashes;
                case "hands.ndjson" -> histories;
                default -> OutputStream.nullOutputStream();
            };
            entry.getValue().copyChecked(source.resolve(entry.getKey()), destination);
        }
        // Link metadata rather than retaining an ever-growing list of completed blocks.
        var metadata = prepared.metadata();
        metadata.put("previous", lastBlock);
        byte[] bytes = RunFiles.json(metadata);
        RunFiles.write(source.resolve("block.json"), bytes);
        SimulationException.checkInterrupted();
        Path target = directory.resolve("blocks").resolve(Long.toString(nextBlock));
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(target.toString());
        }
        RunFiles.moveWithRetry(() -> Files.move(source, target, ATOMIC_MOVE));
        var reference = new LinkedHashMap<String, Object>();
        reference.put("file", "blocks/" + nextBlock + "/block.json");
        reference.put("sha256", Block.hex(Pb1.sha256().digest(bytes)));
        totals.merge(prepared.totals());
        manifest.checkpoint(nextBlock + 1, totals, reference);
        lastBlock = reference;
        nextBlock++;
    }

    SimulationRunner.Result finish() throws IOException {
        SimulationException.checkInterrupted();
        totals.validate(config, config.units());
        histories.close();
        if (!config.history().equals("none")) {
            RunFiles.sync(temporaryHistory);
            RunFiles.moveWithRetry(() -> Files.move(temporaryHistory, directory.resolve("hands.ndjson"), ATOMIC_MOVE));
        }
        String digest = Block.hex(hashes.getMessageDigest().digest());
        RunFiles.write(directory.resolve("summary.json"), RunFiles.json(totals.fields()));
        RunFiles.write(directory.resolve("results.sha256"), (digest + "\n").getBytes(UTF_8));
        return new SimulationRunner.Result(totals.units, totals.hands, totals.decisions, digest);
    }

    // All workers must have stopped before this point. Only remove the files we create.
    private void discardStaging() throws IOException {
        try (var dirs = Files.newDirectoryStream(directory.resolve("blocks"), ".work-*")) {
            for (Path dir : dirs) {
                if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue;
                try (var chunks = Files.newDirectoryStream(dir, ".samples-*.tmp")) {
                    for (Path chunk : chunks) Files.deleteIfExists(chunk);
                }
                for (String file : List.of("hashes.bin", "summary.json", "hands.ndjson", "block.json",
                        ExperienceFile.NAME)) {
                    Files.deleteIfExists(dir.resolve(file));
                }
                Files.delete(dir);
            }
        }
    }

    @Override
    public void close() throws IOException {
        try {
            histories.close();
        } finally {
            Files.deleteIfExists(temporaryHistory);
            if (totals.units != config.units()) discardStaging();
        }
    }
}
