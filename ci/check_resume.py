"""Interrupt our own installed Java CLI with a hard process kill and verify its resumed output."""

import hashlib
import json
import os
from pathlib import Path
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


def verify(root):
    check(LIB.is_dir(), "Run :poker-engine-simulation:installDist first")
    config = read(ROOT / "examples/p0/config/pairs.json")
    config.update(units=2400, blockSize=10)
    path = root / "pairs.json"
    path.write_text(json.dumps(config), encoding="utf-8")
    resumed, clean = root / "resumed", root / "clean"
    point = resumed / "checkpoint.json"
    with subprocess.Popen([*CLI, "run", "--config", str(path), "--out", str(resumed)]) as process:
        try:
            deadline = time.monotonic() + 60
            while process.poll() is None and time.monotonic() < deadline:
                if point.exists() and read(point)["nextBlock"] >= 2:
                    break
                time.sleep(0.005)
            check(process.poll() is None and point.exists(), "Did not reach a live checkpoint")
        finally:
            if process.poll() is None:
                process.kill()
            process.wait(timeout=30)
    check(process.returncode != 0, "The process finished before the kill")
    saved = read(point)
    next_block = saved["nextBlock"]
    check(2 <= next_block < config["units"] // config["blockSize"], "No partial run")
    check(read(resumed / "manifest.json")["status"] == "RUNNING", "Expected interrupted process")
    prefix = {f: (f.stat().st_mtime_ns, digest(f)) for b in range(next_block)
              for f in (resumed / "blocks" / str(b)).iterdir()}

    result = command("resume", "--out", resumed, "--threads", 4)
    reference = command("run", "--config", path, "--out", clean)
    check(result == reference, "CLI counts or hashes differ")
    for f, old in prefix.items():
        check(old == (f.stat().st_mtime_ns, digest(f)), f"Committed file replaced: {f}")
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
