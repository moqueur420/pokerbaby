"""Check both sides of the local Python/Java boundary before collecting any hands."""

import hashlib
from importlib import metadata
import json
import os
from pathlib import Path
import platform
import re
import subprocess
import sys
import tempfile

from .plan import BASELINE, RANGE169, read_json

ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / "poker-engine-training" / "build"
LIB = BUILD / "install" / "poker-engine-training" / "lib"
NATIVE = LIB.parent / "native"
SCHEMAS = {"observationVersion": "hu-features-v1", "actionVersion": "pot-grid-v1",
           "experienceVersion": "ppo-experience-v1"}


def file_sha(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def writable_directory(directory):
    """Resolve the actual write target before mkdir, write probes or training locks."""
    from . import registry

    target = directory.resolve()
    for protected in registry.protected_roots():
        if directory.absolute().is_relative_to(protected) or target.is_relative_to(protected.resolve()):
            raise ValueError(f"{directory}: protected archive")
    # A copied or relocated release retains its identity even outside build/p1.
    for folder in (target, *target.parents):
        manifest = folder / "run.json"
        if manifest.is_file():
            run = read_json(manifest)
            if not isinstance(run, dict) or not isinstance(run.get("experimentId"), str):
                raise ValueError(f"{manifest}: missing experiment identity")
            if run["experimentId"] in registry.protected_ids():
                raise ValueError(f"{folder}: protected archive")
    return target


def project_revision(java_revision):
    """Bind new plans to this checkout and reject a stale installed simulator."""
    if not (ROOT / ".git").exists():
        raise RuntimeError("Cannot identify the project revision. Use a Git checkout")
    try:
        revision = subprocess.check_output(["git", "rev-parse", "--verify", "HEAD"], cwd=ROOT,
                                           text=True, timeout=10).strip()
    except (OSError, subprocess.SubprocessError) as error:
        raise RuntimeError("Cannot identify the Git revision of this checkout") from error
    if not re.fullmatch(r"[a-f0-9]{40}", revision) or revision != java_revision:
        raise RuntimeError("Java revision differs from Git HEAD. Rebuild :poker-engine-training:installDist")
    return revision


def peak_memory():
    """Peak resident bytes of this trainer process since launch."""
    if sys.platform != "win32":
        import resource
        peak = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
        return peak if sys.platform == "darwin" else peak * 1024
    import ctypes
    from ctypes import wintypes

    class ProcessMemoryCounters(ctypes.Structure):
        _fields_ = [("cb", wintypes.DWORD), ("PageFaultCount", wintypes.DWORD),
                    ("PeakWorkingSetSize", ctypes.c_size_t), ("remaining", ctypes.c_size_t * 7)]

    process = ctypes.windll.kernel32.GetCurrentProcess
    process.restype = wintypes.HANDLE
    counters = ProcessMemoryCounters()
    counters.cb = ctypes.sizeof(counters)
    if not ctypes.windll.psapi.GetProcessMemoryInfo(
            wintypes.HANDLE(process()), ctypes.byref(counters), counters.cb):
        raise ctypes.WinError()
    return counters.PeakWorkingSetSize


def _digest(paths):
    digest = hashlib.sha256()
    for path in sorted(paths, key=lambda p: p.as_posix()):
        digest.update(path.relative_to(ROOT).as_posix().encode())
        digest.update(bytes.fromhex(file_sha(path)))
    return digest.hexdigest()


def _packages():
    if sys.version_info[:2] != (3, 12) or sys.implementation.name != "cpython":
        raise RuntimeError(f"python: expected CPython 3.12, got {platform.python_version()}")
    versions = {}
    requirements = ROOT / "requirements"
    try:
        torch = metadata.version("torch")
        profile = "cuda-windows" if "+cu" in torch else "cpu"
        for filename in ("p1-common.txt", f"p1-{profile}.txt"):
            for line in (requirements / filename).read_text(encoding="utf-8").splitlines():
                if not line or line.startswith(("#", "-")):
                    continue
                name, pinned = line.split("==")
                version = metadata.version(name)
                if version != pinned:
                    raise RuntimeError(f"{name}: expected {pinned}, found {version} (requirements/{filename})")
                versions[name] = version
    except metadata.PackageNotFoundError as exc:
        raise RuntimeError(f"Missing package {exc.name}. Install requirements/p1-cpu.txt") from exc
    return versions


def run_java(*args, timeout=None):
    launcher = BUILD / "launcher" / "java.txt"
    if not launcher.is_file() or not LIB.is_dir():
        raise RuntimeError("Java distribution missing. Run Gradle :poker-engine-training:installDist")
    executable = launcher.read_text(encoding="utf-8").strip()
    cmd = [executable, "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8"]
    if sys.platform == "win32" and platform.machine().lower() in ("amd64", "x86_64"):
        if not all((NATIVE / name).is_file() for name in ("onnxruntime.dll", "onnxruntime4j_jni.dll")):
            raise RuntimeError("Missing native libraries. Rebuild :poker-engine-training:installDist")
        cmd.append(f"-Donnxruntime.native.path={NATIVE}")
    # ORT still creates an empty working directory even with a preinstalled
    # native library. Let the parent remove that directory after JVM exit.
    with tempfile.TemporaryDirectory(prefix="pb1-jvm-", dir=BUILD) as work:
        cmd.extend([f"-Djava.io.tmpdir={work}", "-cp", str(LIB / "*"), *args])
        return subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                              errors="replace", timeout=timeout)


def java(*args):
    process = run_java("io.pokerbaby.training.TrainingCli", *args)
    if process.returncode:
        raise RuntimeError(f"Java {args[0]} failed ({process.returncode}): {process.stderr.strip()}")
    return process.stdout


def _check_java():
    import tomllib

    info = json.loads(java("doctor"))
    catalog = tomllib.loads((ROOT / "gradle/libs.versions.toml").read_text(encoding="utf-8"))["versions"]
    for key, expected in {**SCHEMAS, "onnxRuntime": catalog["onnxruntime"], "jackson": catalog["jackson"]}.items():
        if info.get(key) != expected:
            raise RuntimeError(f"Java {key}: expected {expected}. Rebuild :poker-engine-training:installDist")
    return {**info, "jars": sorted(path.name for path in LIB.glob("*.jar"))}


def _processor():
    try:
        if sys.platform == "win32":
            import winreg
            with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"HARDWARE\DESCRIPTION\System\CentralProcessor\0") as key:
                return winreg.QueryValueEx(key, "ProcessorNameString")[0].strip()
        if sys.platform == "linux":
            with Path("/proc/cpuinfo").open(encoding="utf-8") as cpu:
                for line in cpu:
                    if line.startswith("model name"):
                        return line.partition(":")[2].strip()
    except OSError:
        pass
    return platform.processor() or platform.machine()


def _probe(device, profile=BASELINE):
    import torch
    from .policy import checked_forward, make_network, positions

    if device == "cuda":
        if torch.version.cuda is None:
            raise RuntimeError("CPU-only PyTorch build")
        if not torch.cuda.is_available():
            raise RuntimeError("torch.cuda.is_available() returned false")
    network = make_network(42, device, profile)
    optimizer = torch.optim.Adam(network.parameters(), lr=0.0003)
    x = positions().to(device)
    logits, values = checked_forward(network, x)
    loss = logits.square().mean() + values.square().mean()
    loss.backward()
    torch.nn.utils.clip_grad_norm_(network.parameters(), 0.5, error_if_nonfinite=True)
    optimizer.step()
    if not torch.isfinite(loss) or not all(torch.isfinite(p).all() for p in network.parameters()):
        raise RuntimeError("non-finite PyTorch probe")
    return {"device": device, "hardware": torch.cuda.get_device_name() if device == "cuda" else _processor(),
            "probeLoss": loss.item()}


def select_device(requested, profile=BASELINE):
    def probe(device):
        return _probe(device) if profile == BASELINE else _probe(device, profile)

    if requested not in ("cpu", "auto", "cuda"):
        raise ValueError(f"device: {requested}")
    if requested == "cpu":
        return probe("cpu")
    try:
        return probe("cuda")
    except (RuntimeError, OSError, AssertionError) as error:
        if requested == "cuda":
            raise RuntimeError(f"device cuda: {error}") from error
        return {**probe("cpu"), "fallbackReason": f"CUDA unavailable: {error}"}


def doctor(requested, directory, profile=BASELINE):
    directory = writable_directory(directory)
    versions = _packages()
    java_info = _check_java()
    directory.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryFile(dir=directory) as probe:
        probe.write(b"p1")
        probe.flush()

    os.environ.setdefault("CUBLAS_WORKSPACE_CONFIG", ":4096:8")
    import torch
    # Check that both native and Python exporter dependencies can actually be imported.
    from importlib import import_module
    from .policy import OPSET

    for exporter in ("onnx", "onnxscript"):
        import_module(exporter)
    torch.set_num_threads(1)
    torch.use_deterministic_algorithms(True)
    selected = select_device(requested, profile)
    wrapper = ROOT / "gradle/wrapper/gradle-wrapper.properties"
    gradle = re.search(r"gradle-([\d.]+)-bin.zip", wrapper.read_text(encoding="utf-8"))
    if not gradle:
        raise RuntimeError("Cannot identify the Gradle wrapper version")
    sources = [*Path(__file__).parent.glob("*.py"), *ROOT.glob("poker-engine-*/src/main/java/**/*.java"),
               *ROOT.glob("*.gradle.kts"), *ROOT.glob("poker-engine-*/build.gradle.kts"),
               ROOT / "gradle/libs.versions.toml", wrapper, ROOT / "examples/p1/positions.tsv",
               ROOT / "baseline/models.lock.json",
               *ROOT.glob("requirements/p1-*.txt")]
    if profile == RANGE169:
        sources.append(Path(__file__).with_name("ranges.html"))
        selected["policyProfile"] = profile
    return {
        "requestedDevice": requested, **selected, "python": platform.python_version(),
        "os": platform.platform(), "architecture": platform.machine(), "libraries": versions,
        "java": java_info, "schemas": SCHEMAS, "protocol": "PB1",
        "gradle": gradle.group(1), "onnxOpset": OPSET, "cudaRuntime": torch.version.cuda,
        "codeSha256": _digest(sources), "buildSha256": _digest([*LIB.glob("*.jar"), *NATIVE.glob("*.dll")]),
        "determinism": {"torchThreads": torch.get_num_threads(),
                        "torchInteropThreads": torch.get_num_interop_threads(),
                        "deterministicAlgorithms": torch.are_deterministic_algorithms_enabled(),
                        "cublasWorkspaceConfig": os.environ["CUBLAS_WORKSPACE_CONFIG"],
                        "onnxRowsPerCall": 1},
    }
