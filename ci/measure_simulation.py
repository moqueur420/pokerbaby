"""Run P0 §18 measurements on the installed distribution, one warmed JVM per observation."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import statistics
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / "poker-engine-simulation/build"
LIB = BUILD / "install/poker-engine-simulation/lib"
BENCH = BUILD / "classes/java/benchmark"
JAVA = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in os.environ else "java"
TEMPLATE = ROOT / "examples/p0/config/load.json"
THREADS = (1, 2, 4, 8, 16)


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def read(path):
    return json.loads(path.read_bytes())


def write(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def checksum(file):
    with file.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def inspect(path, config, sha, collect):
    """Independently verify every committed part, hash stream and aggregate."""
    manifest = read(path / "manifest.json")
    point = read(path / "checkpoint.json")
    require(manifest["config"] == config and manifest["status"] == "COMPLETED", "Wrong configuration or status")
    require(manifest["revision"] == point["revision"] == sha, "Build an up-to-date installDist")
    require(point["runId"] == manifest["runId"], "Wrong run ID")
    units = config["units"]
    size = config["blockSize"]
    count = (units + size - 1) // size
    require(count == point["nextBlock"] == len(list((path / "blocks").iterdir())), "Block count")
    result = hashlib.sha256()
    experiences = hashlib.sha256()
    total = {}
    previous = None
    samples = binary = experience_bytes = 0
    history = config["history"]
    expected_files = {"summary.json", "hashes.bin"}
    if history != "none":
        expected_files.add("hands.ndjson")
    if collect:
        expected_files.add("experience.ndjson")
    exported = hashlib.sha256()
    for block in range(count):
        folder = path / "blocks" / str(block)
        desc = folder / "block.json"
        part = read(desc)
        start = block * size
        stop = min(units, start + size)
        require((part["block"], part["from"], part["to"], part["hands"]) ==
                (block, start, stop, stop - start), f"Invalid block {block}")
        require(part["previous"] == previous, f"Broken link at {block}")
        previous = dict(file=f"blocks/{block}/block.json", sha256=checksum(desc))
        require(set(part["files"]) == expected_files, f"Wrong parts in {block}")
        for name, info in part["files"].items():
            file = folder / name
            require(info["bytes"] == file.stat().st_size and info["sha256"] == checksum(file),
                    f"Corrupt part {block}/{name}")
        values = read(folder / "summary.json")
        for key, value in values.items():
            total[key] = total.get(key, 0) + value
        hashes = (folder / "hashes.bin").read_bytes()
        binary += len(hashes)
        require(len(hashes) == 32 * (stop - start), "Missing hand hash")
        result.update(hashes)
        if history != "none":
            every = config.get("sampleEvery", 1)
            with (folder / "hands.ndjson").open("rb") as lines:
                for k in range(start, stop, every):
                    line = next(lines)
                    offset = (k - start) * 32
                    require(line.endswith(b"\n") and hashlib.sha256(line[:-1]).digest() == hashes[offset:offset+32],
                            f"Wrong exported hand {k}")
                    exported.update(line)
                require(not lines.read(1), "Extra line")
        if collect:
            with (folder / "experience.ndjson").open("rb") as lines:
                for chunk in iter(lambda: lines.read(1024 * 1024), b""):
                    samples += chunk.count(b"\n")
                    experience_bytes += len(chunk)
                    experiences.update(chunk)
    require(point["lastBlock"] == previous, "Broken head link")
    require(total == read(path / "summary.json") == point["summary"], "Totals differ")
    require(total["hands"] == total["units"] == units and total["netA"] + total["netB"] == 0, "Totals")
    require(total["winsA"] + total["winsB"] + total["ties"] == units, "Incomplete outcomes")
    require((path / "results.sha256").read_bytes() == (result.hexdigest() + "\n").encode(), "Hash differs")
    histories = path / "hands.ndjson"
    count_lines = 0
    if history != "none":
        require(checksum(histories) == exported.hexdigest(), "Export order")
        with histories.open("rb") as lines:
            count_lines = sum(1 for _ in lines)
        require(count_lines == (units if history == "all" else units // 100), "Export count")
    else:
        require(not histories.exists(), "Unexpected export")
    require(not collect or samples == total["hands"] + total["decisions"], "Missing experience")
    return dict(blocks=count, hashBytes=binary, summarySha256=checksum(path / "summary.json"),
                fileBytes=sum(p.stat().st_size for p in path.rglob("*") if p.is_file()),
                exportBytes=histories.stat().st_size if histories.exists() else 0, lines=count_lines,
                experienceBytes=experience_bytes, experienceRows=samples,
                experienceSha256=experiences.hexdigest() if collect else None)


def measure(output, sha, name, units, threads, history="none", batch=-1, collect=False):
    target = output / name
    target.mkdir()
    config = read(TEMPLATE)
    config.update(units=units, threads=threads, history=history)
    if history == "sample":
        config.update(sampleEvery=100)
    if batch >= 0:
        config.update(agentA="uniform-load-v1", agentB="uniform-load-v1")
    if units == 10_000_000:
        require(config == read(TEMPLATE), "Use exact load.json")
    print("Starting", name, flush=True)
    with tempfile.TemporaryDirectory(prefix="pb-measure-") as work:
        folder = Path(work)
        command = [JAVA, "-Xmx1g", "-Xlog:gc:stderr:uptimemillis", "-Dfile.encoding=UTF-8",
                   "-cp", os.pathsep.join(map(str, (BENCH, LIB / "*"))), "io.pokerbaby.simulation.SimulationBenchmark",
                   str(folder), str(units), str(threads), history, str(batch), str(collect).lower()]
        with (target / "gc.log").open("wb") as gc, (target / "jvm.ndjson").open("wb") as log:
            subprocess.run(command, cwd=ROOT, stdout=log, stderr=gc, timeout=3600, check=True)
        data = read(folder / "measurement.json")
        require(data["java"].startswith("21.") and data["warmupHands"] == 100_000, "Java or warmup")
        require(data["maxHeapBytes"] == 1024**3, "Wrong Xmx")
        require(data["hands"] == units and data["threads"] == threads, "Profile mismatch")
        run = folder / "run"
        data.update(inspect(run, config, sha, collect))
        require(read(run / "summary.json")["decisions"] == data["decisions"], "Decision count")
        require((run / "results.sha256").read_text().strip() == data["resultsSha256"], "Unexpected result")
        for file in ("manifest.json", "checkpoint.json", "summary.json", "results.sha256"):
            shutil.copyfile(run / file, target / file)
        data.update(name=name, revision=sha)
        pauses = []
        for line in (target / "gc.log").read_text(encoding="utf-8").splitlines():
            match = re.match(r"\[(\d+)ms\].*Pause .*? ([0-9.]+)ms$", line)
            if match and data["startUptimeMillis"] <= int(match[1]) <= data["endUptimeMillis"]:
                pauses.append((int(match[1]), float(match[2])))
        require(pauses or data["collections"] == 0, "Missing GC log")
        data.update(pauseCount=len(pauses), pauseMaxMillis=max((p for _, p in pauses), default=0),
                    pauseTotalMillis=round(sum(p for _, p in pauses), 3))
        if units == 10_000_000:
            progress = [json.loads(line) for line in (target / "jvm.ndjson").read_bytes().splitlines()[:-1]]
            require([row["hands"] for row in progress] == list(range(100_000, units+1, 100_000)), "Progress")
            require(data["blocks"] == 1000 and data["hashBytes"] == 320_000_000, "Load size")
            prev = data["startUptimeMillis"] - 1
            for index, row in enumerate(progress, start=1):
                require(row["nextBlock"] == 10 * index, "Missing committed block")
                span = [duration for time, duration in pauses if prev < time <= row["uptimeMillis"]]
                row.update(intervalMaxPauseMs=max(span, default=0), intervalPausesMs=round(sum(span), 3))
                prev = row["uptimeMillis"]
            write(target / "progress.json", progress)
        print(name, round(data["handsPerSecond"]), "hands/s", data["resultsSha256"], flush=True)
        write(target / "measurement.json", data)
        return data


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("out", type=Path)
    parser.add_argument("--profile", choices=["all", "scale", "load", "export", "model"], default="all")
    args = parser.parse_args()
    output = args.out.resolve()
    output.mkdir(parents=True, exist_ok=False)
    sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    require(BENCH.exists() and LIB.exists(), "Build benchmarkClasses and installDist first")
    results = []
    summary = {}
    if args.profile in ("all", "scale"):
        for attempt in range(1, 4):
            for threads in THREADS if attempt % 2 else THREADS[::-1]:
                results.append(measure(output, sha, f"scale-{threads}-{attempt}", 1_000_000, threads))
        require(len({(r["resultsSha256"], r["summarySha256"]) for r in results}) == 1, "Scaling differs")
        for threads in THREADS:
            rows = [r for r in results if r["threads"] == threads]
            median = statistics.median(r["handsPerSecond"] for r in rows)
            summary[threads] = dict(median=median, speedup=median / summary[1]["median"] if threads > 1 else 1,
                                    peakHeapBytes=max(r["peakHeapBytes"] for r in rows))
        write(output / "scaling.json", summary)
    if args.profile in ("all", "load"):
        results.append(measure(output, sha, "load", 10_000_000, 4))
    if args.profile in ("all", "export"):
        rows = [measure(output, sha, "export-" + mode, 100_000, 4, mode) for mode in ("none", "sample", "all")]
        require(len({(r["resultsSha256"], r["summarySha256"]) for r in rows}) == 1, "Export differs")
        results.extend(rows)
    if args.profile in ("all", "model"):
        rows = []
        for batch, collect in ((0, False), (1, False), (8, False), (1024, False), (0, True), (8, True)):
            label = f"model-{batch}" + ("-sink" if collect else "")
            rows.append(measure(output, sha, label, 100_000, 4, batch=batch, collect=collect))
        require(len({(r["resultsSha256"], r["summarySha256"]) for r in rows}) == 1, "Model play differs")
        require(rows[-1]["experienceSha256"] == rows[-2]["experienceSha256"], "Experience differs")
        results.extend(rows)
    write(output / "measurements.json", results)
    print("Verified", len(results), "warmed series", sha, flush=True)


if __name__ == "__main__":
    main()
