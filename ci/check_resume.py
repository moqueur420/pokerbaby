"""Stop child JVMs running the CLI and the model example. Compare resumed runs with clean ones."""

import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
LIB = ROOT / "poker-engine-simulation/build/install/poker-engine-simulation/lib"
JAVA = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in os.environ else "java"
CLI = [JAVA, "-Xmx256m", "-cp", str(LIB / "*"), "io.pokerbaby.simulation.SimulationCli"]


def read(path):
    return json.loads(path.read_bytes())


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def command(*args):
    return subprocess.run([*CLI, *map(str, args)], check=True, capture_output=True, timeout=300).stdout.decode()


def read_live_checkpoint(point):
    """Read one snapshot while Java is publishing checkpoints."""
    # Windows can deny a read during atomic replacement. Match RunFiles.moveWithRetry.
    retries = 6
    for attempt in range(retries + 1):
        try:
            return point.read_bytes()
        except FileNotFoundError:
            return None  # The first checkpoint may not exist yet.
        except PermissionError:
            if os.name != "nt" or attempt == retries:
                raise
            time.sleep(0.01 * (2 ** attempt))


def stop_early(work, args, folder):
    """Retain a real previous checkpoint as well as the one that survives process death."""
    point = folder / "checkpoint.json"
    previous = None
    with subprocess.Popen(args, cwd=work) as process:
        try:
            deadline = time.monotonic() + 60
            while process.poll() is None and time.monotonic() < deadline:
                snapshot = read_live_checkpoint(point)
                if snapshot is not None:
                    number = json.loads(snapshot)["nextBlock"]
                    if previous is None and number >= 1:
                        previous = snapshot
                    elif previous is not None and number > json.loads(previous)["nextBlock"]:
                        break
                time.sleep(0.005)
            check(process.poll() is None and previous is not None, "Did not reach a live checkpoint")
        finally:
            if process.poll() is None:
                process.kill()
            process.wait(timeout=30)
    check(process.returncode != 0, "The process finished before the kill")
    check(read(folder / "manifest.json")["status"] == "RUNNING", "Expected interrupted process")
    check(json.loads(previous)["nextBlock"] < read(point)["nextBlock"], "No second checkpoint")
    return previous


def retained(folder, count):
    return {f: (f.stat().st_mtime_ns, digest(f)) for b in range(count)
            for f in (folder / "blocks" / str(b)).iterdir()}


def model_recovery(root):
    # The unmodified example resolves its configuration relative to its working directory.
    # Run it in a temporary directory, never editing the distributed configuration.
    example = Path("examples/simulation")
    config = read(ROOT / example / "batch.json")
    config.update(units=512, threads=1, history="all")
    (root / example).mkdir(parents=True)
    (root / example / "batch.json").write_text(json.dumps(config), encoding="utf-8")
    javac = Path(os.environ["JAVA_HOME"]) / "bin/javac" if "JAVA_HOME" in os.environ else "javac"
    subprocess.run([javac, "-cp", str(LIB / "*"), "-d", root, ROOT / example / "BatchExample.java"],
                   check=True, timeout=60)
    model = [JAVA, "-Xmx256m", "-cp", os.pathsep.join(map(str, (root, LIB / "*"))), "BatchExample"]

    def invoke(*args, corrupt=False):
        result = subprocess.run([*model, *args], cwd=root, capture_output=True, timeout=180)
        if corrupt:
            check(result.returncode != 0 and b"CHECKPOINT_CORRUPT" in result.stderr, "Corruption accepted")
        else:
            result.check_returncode()
        return result.stdout

    after, before, clean, bad = (root / name for name in ("after", "before", "reference", "corrupt"))
    earlier = stop_early(root, [*model, after], after)
    # Model both outcomes of atomic replacement using two snapshots of the same run.
    shutil.copytree(after, before)
    (before / "checkpoint.json").write_bytes(earlier)
    shutil.copytree(after, bad)
    part = bad / "blocks/0/experience.ndjson"
    original = part.read_bytes()
    part.write_bytes(bytes([original[0] ^ 1]) + original[1:])
    damaged = retained(bad, 1)
    invoke(bad, "--resume", corrupt=True)
    check(retained(bad, 1) == damaged, "Damaged prefix was overwritten")

    reference = invoke(clean)
    point = read(clean / "checkpoint.json")
    for folder in (before, after):
        saved = read(folder / "checkpoint.json")
        offset = saved["nextBlock"]
        check(0 < offset < point["nextBlock"], "Incomplete interruption case")
        prefix = retained(folder, offset)
        check(invoke(folder, "--resume") == reference, "Model result or reproduced pair differs")
        check(retained(folder, offset) == prefix, "Confirmed model data was replaced")
        final = read(folder / "checkpoint.json")
        check(final["summary"] == point["summary"] and final["nextBlock"] == point["nextBlock"],
              "Wrong model checkpoint totals")
        check({p.name for p in (folder / "blocks").iterdir()} == {str(b) for b in range(point["nextBlock"])},
              "Unexpected model block or leftover temporary directory")
        manifest = read(folder / "manifest.json")
        check(manifest["status"] == "COMPLETED" and manifest["runId"] == saved["runId"], "Run identity changed")
        check([a["threads"] for a in manifest["attempts"]] == [1, 4], "Wrong worker counts")
        check(manifest["attempts"][1]["fromBlock"] == offset, "Wrong model restart offset")
        for name in ("summary.json", "results.sha256", "hands.ndjson"):
            check(digest(folder / name) == digest(clean / name), "Resumed model differs: " + name)
        previous = None
        decisions = ends = 0
        stream = hashlib.sha256()
        for block in range(point["nextBlock"]):
            file = Path("blocks") / str(block) / "experience.ndjson"
            data = (folder / file).read_bytes()
            check(data == (clean / file).read_bytes(), "Experience changed at block " + str(block))
            stream.update(data)
            for line in data.splitlines():
                row = json.loads(line)
                key = (row["unit"], row["leg"], row["handIndex"], row.get("decisionIndex", 100_000))
                check(previous is None or previous < key, "Duplicate or unordered experience")
                previous = key
                decisions += row["type"] == "decision"
                ends += row["type"] == "end"
        check(decisions == point["summary"]["decisions"] and ends == config["units"] * 2, "Missing records")
        print(json.dumps(dict(snapshot=folder.name, fromBlock=offset, decisions=decisions, hands=ends,
                              experienceSha256=stream.hexdigest())))


def verify(root):
    check(LIB.is_dir(), "Run :poker-engine-simulation:installDist first")
    config = read(ROOT / "examples/p0/config/pairs.json")
    config.update(units=2400, blockSize=10)
    path = root / "pairs.json"
    path.write_text(json.dumps(config), encoding="utf-8")
    resumed, clean = root / "resumed", root / "clean"
    point = resumed / "checkpoint.json"
    stop_early(root, [*CLI, "run", "--config", path, "--out", resumed], resumed)
    saved = read(point)
    next_block = saved["nextBlock"]
    check(2 <= next_block < config["units"] // config["blockSize"], "No partial run")
    prefix = retained(resumed, next_block)

    result = command("resume", "--out", resumed, "--threads", 4)
    reference = command("run", "--config", path, "--out", clean)
    check(result == reference, "CLI counts or hashes differ")
    check(prefix == retained(resumed, next_block), "Committed files changed")
    files = ("summary.json", "results.sha256", "hands.ndjson")
    hashes = {name: digest(resumed / name) for name in files}
    for name in files:
        check(hashes[name] == digest(clean / name), f"Mismatch: {name}")
    manifest = read(resumed / "manifest.json")
    check(manifest["status"] == "COMPLETED" and manifest["runId"] == saved["runId"], "Run identity changed")
    check(manifest["attempts"][1]["fromBlock"] == next_block, "Wrong restart offset")
    check([a["threads"] for a in manifest["attempts"]] == [1, 4], "Wrong worker counts")
    check(read(point)["summary"] == read(clean / "summary.json"), "Wrong checkpoint totals")
    with (resumed / "hands.ndjson").open("rb") as hands:
        check(sum(1 for _ in hands) == 2 * config["units"], "Incomplete pair")
    print(json.dumps(dict(revision=manifest["revision"], threads=[1, 4], nextBlock=next_block,
                          retainedFiles=len(prefix), files=hashes, result=result.strip())))


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="pb-kill-") as directory:
        verify(Path(directory))
        model_recovery(Path(directory) / "model")
