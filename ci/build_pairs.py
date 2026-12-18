"""Run both historical snapshots on the same runner, using Bash on both OSes."""
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import statistics
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET

VERSIONS = ("b6179d2d87cefdbe50ad63e2d85c5d61da1db544", "2344842258df45d3119add80297cff3e0146bf30")
OUTPUT = Path("build/pairs").resolve()
BASH = os.environ.get("PAIR_BASH", "bash")
LOCAL_DISTS = os.environ.get("PAIR_OFFLINE_DISTS")
GOLDEN_SHA = "341e51fff3cc6555381fdbd220a8f04f9ac86d81914ea9ca3b61db4e743649a9"


def run(version, mode, label, home):
    directory = OUTPUT / f"{mode}-{label}-{version[:7]}"
    directory.mkdir()
    with tempfile.TemporaryDirectory() as temp:
        # git archive preserves the executable bit and excludes previous outputs.
        with subprocess.Popen(["git", "archive", version], stdout=subprocess.PIPE) as archive:
            subprocess.run(["tar", "-xf", "-", "-C", temp], stdin=archive.stdout, check=True)
        if archive.returncode:
            raise RuntimeError("git archive failed")
        corpus = Path(temp) / "poker-engine-core/src/test/resources/golden/hands-v1.txt"
        if hashlib.sha256(corpus.read_bytes()).hexdigest() != GOLDEN_SHA:
            raise RuntimeError(f"Golden data differs in {version}")
        command = "./gradlew build --no-daemon --stacktrace"
        if mode == "cold":
            command += " --no-build-cache"
        if LOCAL_DISTS:
            command += " --offline"
        with (directory / "gradle.log").open("wb") as log:
            started_at = time.time()
            start = time.perf_counter()
            result = subprocess.run([BASH, "-c", command], cwd=temp,
                                    env=dict(os.environ, GRADLE_USER_HOME=str(home)),
                                    stdout=log, stderr=subprocess.STDOUT)
            elapsed = time.perf_counter() - start
            finished_at = time.time()
        durations = {}
        for report in Path(temp).glob("*/build/test-results/test/TEST-*.xml"):
            durations[report.name] = float(ET.parse(report).getroot().attrib["time"])
            shutil.copyfile(report, directory / report.name)
        statuses = {}
        for line in (directory / "gradle.log").read_text(encoding="utf-8", errors="replace").splitlines():
            if line.startswith("> Task :"):
                name, _, outcome = line.removeprefix("> Task ").partition(" ")
                statuses[name] = outcome or "EXECUTED"
        row = dict(version=version, mode=mode, pair=label, seconds=elapsed, tasks=statuses,
                   status=result.returncode, junit=durations, start_unix=started_at, end_unix=finished_at)
        (directory / "timing.json").write_text(json.dumps(row), encoding="utf-8")
        print(mode, label, version[:7], elapsed, result.returncode, flush=True)
        return row


def main():
    OUTPUT.mkdir(parents=True, exist_ok=True)
    metadata = {k: os.getenv(k) for k in ("ImageOS", "ImageVersion", "JAVA_HOME", "GITHUB_RUN_ID")}
    metadata["cpu"] = platform.processor() if os.name == "nt" else subprocess.check_output(["lscpu"], text=True)
    metadata["bash"] = BASH
    metadata["offline"] = bool(LOCAL_DISTS)
    metadata["wrapper"] = {v: subprocess.check_output(
        ["git", "show", f"{v}:gradle/wrapper/gradle-wrapper.properties"], text=True) for v in VERSIONS}
    metadata["jdk"] = subprocess.run(["java", "-version"], text=True, capture_output=True).stderr
    (OUTPUT / "runner.json").write_text(json.dumps(metadata), encoding="utf-8")
    with tempfile.TemporaryDirectory() as temp:
        homes = {v: Path(temp) / v[:7] for v in VERSIONS}
        for v in VERSIONS:
            if LOCAL_DISTS:
                shutil.copytree(LOCAL_DISTS, homes[v] / "wrapper/dists")
            if run(v, "warm", "prepare", homes[v])["status"]:
                raise RuntimeError("Gradle preparation failed")
        for mode in ("cold", "warm"):
            times = {v: [] for v in VERSIONS}
            for attempt in range(1, 11):
                order = VERSIONS if len(times[VERSIONS[0]]) % 2 == 0 else VERSIONS[::-1]
                pair = [run(v, mode, attempt, homes[v]) for v in order]
                if any(r["status"] for r in pair):
                    continue
                for row in pair:
                    times[row["version"]].append(row["seconds"])
                if len(times[VERSIONS[0]]) == 5:
                    break
            else:
                raise RuntimeError("Insufficient complete pairs")
            medians = [statistics.median(times[v]) for v in VERSIONS]
            summary = dict(seconds=times, medians=medians, ratio=medians[0] / medians[1],
                           spread=[(max(times[v]) - min(times[v])) / medians[i] for i, v in enumerate(VERSIONS)])
            (OUTPUT / f"{mode}.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
            print(mode, summary)


if __name__ == "__main__":
    main()
