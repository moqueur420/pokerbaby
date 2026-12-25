"""Smoke-test the installed CLI and standalone Java example on Windows or Linux."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
DIST = ROOT / "poker-engine-simulation/build/install/poker-engine-simulation"
CLI = DIST / "bin" / ("poker-engine-simulation.bat" if os.name == "nt" else "poker-engine-simulation")
EXAMPLES = ROOT / "examples/p0"


def check(ok, label):
    if not ok:
        raise RuntimeError(label)


def cli(*args, expected=0):
    run = subprocess.run([str(CLI), *map(str, args)], cwd=ROOT, timeout=60, capture_output=True)
    check(run.returncode == expected, f"Unexpected CLI status {run.returncode}: {run.stderr[:300]!r}")
    if expected:
        check(run.stderr and not run.stdout, "Missing CLI diagnostic")
    return run.stdout


def read(file):
    return json.loads(file.read_bytes())


def installed(root):
    sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    library = next((DIST / "lib").glob("poker-engine-simulation-*.jar"))
    with zipfile.ZipFile(library) as jar:
        check(jar.read("pokerbaby-revision.txt").decode().strip() == sha, "Build SHA differs")
        check(not any("SeededHands" in path or "SimulationBenchmark" in path for path in jar.namelist()),
              "Test or measurement code found in distribution")
    expected = (EXAMPLES / "expected/hands.ndjson").read_bytes().splitlines(keepends=True)
    for name in ("pairs", "pairs-parallel", "sample"):
        folder = root / name
        config = EXAMPLES / "config" / (name + ".json")
        cli("run", "--config", config, "--out", folder)
        subprocess.run([sys.executable, str(EXAMPLES / "check.py"), str(folder)]
                       + (["--sample"] if name == "sample" else []), cwd=ROOT, timeout=30, check=True)
        manifest = read(folder / "manifest.json")
        check(manifest["config"] == read(config) and manifest["revision"] == sha, "Wrong manifest")
        check(manifest["status"] == "COMPLETED" and manifest["jdk"].startswith("21."), "Status or Java")
        for unit in (0, 1, 7):
            replay = cli("reproduce", "--out", folder, "--unit", unit)
            check(replay == b"".join(expected[unit*2:unit*2+2]), f"Replay differs for {name} unit {unit}")
        cli("resume", "--out", folder, expected=2)
    check(b"outcomeVerified=true" in cli("verify", "--input", EXAMPLES / "valid/fold.json"), "Import")
    cli("verify", "--input", EXAMPLES / "invalid/payout.json", expected=4)
    bad = root / "bad.json"
    bad.write_text('{"seed":23,}', encoding="utf-8")
    cli("run", "--config", bad, "--out", root / "bad", expected=2)
    check(not (root / "bad").exists(), "Invalid input created output")
    match = read(EXAMPLES / "config/match.json")
    match.update(agentA="calling-v1", agentB="calling-v1", maxHandsPerMatch=1)
    source = root / "limit.json"
    source.write_text(json.dumps(match), encoding="utf-8")
    cli("run", "--config", source, "--out", root / "limit")
    check(read(root / "limit/summary.json")["matchesLimited"] == match["units"], "LIMIT")
    print("CLI OK", sha, "pairs, sample, replay, invalid input, verify, LIMIT")


def model_example(root):
    directory = root / "example"
    result = subprocess.run(["java", "-cp", str(DIST / "lib" / "*"), "examples/simulation/BatchExample.java",
                             str(directory)], cwd=ROOT, capture_output=True, timeout=60, check=True)
    check(len(result.stdout.splitlines()) == 3, "Missing example pair")
    point = read(directory / "checkpoint.json")
    check(not (directory / "hands.ndjson").exists(), "history=none")
    previous = None
    samples = ends = 0
    for b in range(point["nextBlock"]):
        folder = directory / "blocks" / str(b)
        data = (folder / "experience.ndjson").read_bytes()
        meta = read(folder / "block.json")["files"]["experience.ndjson"]
        check(meta == dict(bytes=len(data), sha256=hashlib.sha256(data).hexdigest()), "Experience checksum")
        for line in data.splitlines():
            record = json.loads(line)
            key = (record["unit"], record["leg"], record["handIndex"], record.get("decisionIndex", 100_000))
            check(previous is None or previous < key, "Unordered experience")
            previous = key
            if record["type"] == "decision":
                samples += 1
                check(("model" in record) == (record["player"] == "A"), "Unexpected synthetic model data")
                if "model" in record:
                    policy = record["model"]
                    index = policy["index"]
                    check(policy["mask"][index] and policy["actions"][index] == record["action"], "Choice")
            else:
                check(record["type"] == "end" and record["netA"] + record["netB"] == 0, "End")
                ends += 1
    check((samples, ends) == (point["summary"]["decisions"], point["summary"]["hands"]), "Record counts")
    print("Java example OK", samples, "decisions,", ends, "settlements")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="pb-cli-") as temp:
        installed(Path(temp))
        model_example(Path(temp))
