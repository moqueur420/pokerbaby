"""Repeat P0.1 single-thread scenarios, with identical JVM options and checked batch sums."""
import argparse
import csv
import ctypes
import io
import json
import os
from pathlib import Path
import re
import statistics
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
MODULE = "poker-engine-core"
BUILD = ROOT / MODULE / "build/classes/java"
ORIGINAL = "2344842258df45d3119add80297cff3e0146bf30"
JAVA = Path(os.environ["JAVA_HOME"]) / "bin"
OPTIONS = ["-Xms512m", "-Xmx512m", "-XX:ActiveProcessorCount=1", "-XX:+UseSerialGC"]


def original_classes(folder):
    source = f"{MODULE}/src/main/java"
    data = subprocess.check_output(["git", "archive", "--format=zip", ORIGINAL, source], cwd=ROOT)
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        archive.extractall(folder)
    files = sorted((folder / source).rglob("*.java"))
    args = folder / "inputs.txt"
    args.write_text("\n".join(f'"{p.relative_to(folder).as_posix()}"' for p in files), encoding="utf-8")
    subprocess.run([str(JAVA / "javac"), "--release", "21", "-encoding", "UTF-8", "-d", "classes",
                    "@inputs.txt"], cwd=folder, check=True)
    return folder / "classes"


def affinity():
    # Keep only this measurement process and its own children on one available logical CPU.
    if os.name == "nt":
        kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        handle = ctypes.c_void_p(-1)
        available, system = ctypes.c_size_t(), ctypes.c_size_t()
        if not kernel.GetProcessAffinityMask(handle, ctypes.byref(available), ctypes.byref(system)):
            raise ctypes.WinError(ctypes.get_last_error())
        mask = 4 if available.value & 4 else available.value & -available.value
        if not kernel.SetProcessAffinityMask(handle, ctypes.c_size_t(mask)):
            raise ctypes.WinError(ctypes.get_last_error())
        return mask.bit_length() - 1
    if hasattr(os, "sched_getaffinity"):
        allowed = os.sched_getaffinity(0)
        cpu = 2 if 2 in allowed else min(allowed)
        os.sched_setaffinity(0, {cpu})
        return cpu
    return None


def measure(directory, classes, version, name, jvm, checksums):
    cp = os.pathsep.join(map(str, (BUILD / "benchmark", classes)))
    command = [str(JAVA / "java"), *OPTIONS, "-cp", cp, "io.pokerbaby.benchmark." + name]
    print(version[:7], name, jvm, flush=True)
    data = subprocess.check_output(command, cwd=ROOT, timeout=600).decode("utf-8")
    (directory / f"{version[:7]}-{name}-{jvm}.log").write_text(data, encoding="utf-8")
    rows = []
    for line in data.splitlines():
        if line.startswith("Case: "):
            label = line.split("; operations/batch=")[0][6:]
        match = re.fullmatch(r"  (Warmup|Pass) (\d): (\d+) operations, ([0-9.]+) s, (\d+) operations/s; "
                             r"checksum=(-?\d+); bytes/op=([0-9.]+)", line)
        if match:
            kind, step, ops, seconds, rate, checksum, allocated = match.groups()
            if checksums[label] != int(checksum) or float(seconds) < 1:
                raise RuntimeError(f"Incorrect batch or pass duration: {label}")
            rows.append(dict(revision=version, scenario=label, jvm=jvm, kind=kind, step=int(step),
                             operations=int(ops), seconds=float(seconds), rate=int(rate),
                             checksum=int(checksum), bytesPerOperation=float(allocated)))
    if len(rows) != {"ValueBenchmark": 10, "HandEvaluatorBenchmark": 20, "HandEngineBenchmark": 30}[name]:
        raise RuntimeError("Missing or repeated passes")
    return rows


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("out", type=Path)
    folder = parser.parse_args().out.resolve()
    folder.mkdir(parents=True, exist_ok=False)
    sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    if not (BUILD / "benchmark").is_dir():
        raise RuntimeError("Build :poker-engine-core:benchmarkClasses first")
    with (ROOT / "docs/measurements/p01-benchmarks.tsv").open(encoding="utf-8") as file:
        expected = {r["case"]: int(r["checksum"]) for r in csv.DictReader(file, delimiter="\t")}
    rows = []
    with tempfile.TemporaryDirectory(prefix="pb-core-") as work:
        old = original_classes(Path(work))
        cpu = affinity()
        for jvm in (1, 2, 3):
            pair = [(old, ORIGINAL, "ValueBenchmark"), (BUILD / "main", sha, "HandEngineBenchmark")]
            for classes, version, name in (pair if jvm != 2 else pair[::-1]):
                rows.extend(measure(folder, classes, version, name, jvm, expected))
            rows.extend(measure(folder, BUILD / "main", sha, "HandEvaluatorBenchmark", jvm, expected))
    with (folder / "passes.tsv").open("w", newline="", encoding="utf-8") as file:
        table = csv.DictWriter(file, fieldnames=rows[0].keys(), delimiter="\t", lineterminator="\n")
        table.writeheader()
        table.writerows(rows)
    summary = []
    for version, label in sorted({(r["revision"], r["scenario"]) for r in rows}):
        rates, sizes = [], []
        for jvm in (1, 2, 3):
            passes = [r for r in rows if r["revision"] == version and r["scenario"] == label and r["jvm"] == jvm]
            times = [r for r in passes if r["kind"] == "Pass"]
            if len(passes) != 5 or len(times) != 3:
                raise RuntimeError("Missing warmup or sample")
            rates.append(statistics.median(r["rate"] for r in times))
            sizes.append(statistics.median(r["bytesPerOperation"] for r in times))
        row = dict(revision=version, case=label, minimum=min(rates), median=statistics.median(rates),
                   maximum=max(rates), bytesPerOperation=statistics.median(sizes), checksum=expected[label])
        summary.append(row)
        print(row, flush=True)
    (folder / "summary.json").write_text(json.dumps(dict(cpu=cpu, options=OPTIONS, results=summary), indent=2)
                                         + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
