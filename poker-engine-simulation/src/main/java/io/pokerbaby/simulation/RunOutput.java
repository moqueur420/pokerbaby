package io.pokerbaby.simulation;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.security.DigestOutputStream;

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
    private long nextBlock;

    RunOutput(RunConfig config, Path directory) throws IOException {
        this.config = config;
        this.directory = directory;
        Files.createDirectory(directory.resolve("blocks"));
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
        Path source = block.staging(directory);
        for (var entry : prepared.parts().entrySet()) {
            OutputStream destination = switch (entry.getKey()) {
                case "hashes.bin" -> hashes;
                case "hands.ndjson" -> histories;
                default -> OutputStream.nullOutputStream();
            };
            entry.getValue().copyChecked(source.resolve(entry.getKey()), destination);
        }
        Files.write(source.resolve("block.json"), RunFiles.json(prepared.metadata()), CREATE_NEW);
        Files.move(source, directory.resolve("blocks").resolve(Long.toString(nextBlock)), ATOMIC_MOVE);
        totals.merge(prepared.totals());
        nextBlock++;
    }

    SimulationRunner.Result finish() throws IOException {
        SimulationException.checkInterrupted();
        totals.validate(config, config.units());
        histories.close();
        if (!config.history().equals("none")) {
            Files.move(temporaryHistory, directory.resolve("hands.ndjson"), ATOMIC_MOVE);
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
                for (String file : List.of("hashes.bin", "summary.json", "hands.ndjson", "block.json")) {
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
