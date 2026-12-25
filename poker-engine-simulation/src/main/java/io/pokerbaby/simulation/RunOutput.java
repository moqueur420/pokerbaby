package io.pokerbaby.simulation;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** The coordinator commits whole blocks and rebuilds all final files from the verified prefix. */
final class RunOutput implements AutoCloseable {
    private final RunConfig config;
    private final Path directory;
    private final Summary totals;
    private final RunManifest manifest;
    private long nextBlock;
    private Map<String, Object> lastBlock;

    RunOutput(RunConfig config, Path directory, RunManifest manifest) throws IOException {
        this(config, directory, manifest, null);
    }

    RunOutput(RunConfig config, Path directory, RunManifest manifest, Checkpoint prefix) throws IOException {
        this.manifest = manifest;
        this.config = config;
        this.directory = directory;
        if (prefix == null) {
            totals = new Summary();
            Files.createDirectory(directory.resolve("blocks"));
            manifest.checkpoint(0, totals, null);
        } else {
            nextBlock = prefix.nextBlock();
            lastBlock = prefix.lastBlock();
            totals = prefix.totals();
            RunFiles.discardTail(directory, nextBlock, true);
        }
    }

    long nextBlock() {
        return nextBlock;
    }

    void accept(Block.Prepared prepared) throws IOException {
        SimulationException.checkInterrupted();
        Block block = Block.at(config, nextBlock);
        if (!block.equals(prepared.block()) || block.from() != totals.units) {
            throw new SimulationException(4, "Unexpected block: " + prepared.block().number(), null);
        }
        prepared.totals().validate(config, block.to() - block.from());
        if (!prepared.parts().keySet().equals(Checkpoint.names(config, manifest.collectsExperience()))
                || prepared.parts().get("hashes.bin").bytes() != 32L * prepared.totals().hands) {
            throw new SimulationException(4, "Invalid block files: " + nextBlock, null);
        }
        Path source = block.staging(directory);
        for (var entry : prepared.parts().entrySet()) {
            entry.getValue().copyChecked(source.resolve(entry.getKey()), OutputStream.nullOutputStream());
        }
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
        var reference = Checkpoint.link(nextBlock, bytes);
        totals.merge(prepared.totals());
        manifest.checkpoint(nextBlock + 1, totals, reference);
        lastBlock = reference;
        nextBlock++;
    }

    SimulationRunner.Result finish() throws IOException {
        SimulationException.checkInterrupted();
        totals.validate(config, config.units());
        var checkpoint = manifest.loadCheckpoint();
        if (checkpoint.nextBlock() != nextBlock || !checkpoint.totals().fields().equals(totals.fields())
                || !checkpoint.lastBlock().equals(lastBlock)) {
            throw new SimulationException(4, "CHECKPOINT_CORRUPT: unexpected final checkpoint", null);
        }
        boolean export = !config.history().equals("none");
        Path temp = directory.resolve(".hands.tmp");
        var hashes = new DigestOutputStream(OutputStream.nullOutputStream(), Pb1.sha256());
        try {
            try (var histories = export ? new BufferedOutputStream(Files.newOutputStream(temp, CREATE_NEW))
                    : OutputStream.nullOutputStream()) {
                checkpoint.scan(directory, manifest, hashes, histories);
            }
            if (export) RunFiles.publish(temp, directory.resolve("hands.ndjson"));
        } finally {
            if (export) Files.deleteIfExists(temp);
        }
        String digest = Block.hex(hashes.getMessageDigest().digest());
        RunFiles.write(directory.resolve("summary.json"), RunFiles.json(totals.fields()));
        RunFiles.write(directory.resolve("results.sha256"), (digest + "\n").getBytes(UTF_8));
        Files.deleteIfExists(directory.resolve("failure.json"));
        return new SimulationRunner.Result(totals.units, totals.hands, totals.decisions, digest);
    }

    @Override public void close() throws IOException {
        if (totals.units != config.units()) RunFiles.discardTail(directory, nextBlock, false);
    }
}
