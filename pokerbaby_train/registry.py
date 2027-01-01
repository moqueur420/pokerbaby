"""Pinned P1.7/P1.7.1 inputs. Never regenerate the registry from the run being checked."""

from dataclasses import dataclass
import hashlib
import json
from pathlib import Path
import re

from . import plan, runtime

LOCK = runtime.ROOT / "baseline/models.lock.json"
# Pin the reviewed release including its paths and seed reservations. Ignore Git line endings.
LOCK_SHA256 = "741f8769e6feb7cc01dce2a7ba47f59434e7a29e1ece83a55404e35397f4e591"


def _digest(data):
    return hashlib.sha256(json.dumps(data, sort_keys=True).encode()).hexdigest()


def _lock():
    lock = plan.read_json(LOCK)
    if _digest(lock) != LOCK_SHA256:
        raise ValueError(f"{LOCK}: models.lock.json checksum mismatch")
    return lock


def _archives():
    lock = _lock()
    return (*lock["runs"], lock["smoke"])


def protected_roots():
    return tuple(runtime.ROOT / "build/p1" / item["directory"] for item in _archives())


def protected_ids():
    return frozenset(item["experimentId"] for item in _archives())


def check_seeds(settings, schedule):
    """Keep the P1.8 final deals out of new plans, including automatically derived seeds."""
    reserved = {seed for item in _lock()["runs"] for seed in item["reservedSeeds"].values()}
    used = {settings["seed"]: "seed", **plan.reservations(settings)}
    used.update({fields["seed"]: name for _, name, fields in schedule})
    for seed, name in used.items():
        if seed in reserved:
            raise ValueError(f"{name}: reserved P1.8 seed {seed}")


def _require_sha(value):
    if not isinstance(value, str) or not re.fullmatch("[0-9a-f]{64}", value):
        raise ValueError("Expected lowercase SHA-256")


def _check_file(path, expected):
    if runtime.file_sha(path) != expected:
        raise ValueError(f"{path}: checksum mismatch")


@dataclass(frozen=True)
class ModelKey:
    experiment_id: str
    profile: str
    generation: int
    model_sha256: str
    search_sha256: str | None = None
    abstraction_sha256: str | None = None
    runtime_sha256: str | None = None

    def __post_init__(self):
        if not isinstance(self.experiment_id, str) or not self.experiment_id.strip():
            raise ValueError("Expected experimentId")
        if type(self.generation) is not int or self.generation < 0:
            raise ValueError("Invalid generation")
        _require_sha(self.model_sha256)
        rules = (self.search_sha256, self.abstraction_sha256, self.runtime_sha256)
        if self.profile == "sog-hunl-v1":
            for value in rules:
                _require_sha(value)
        elif self.profile not in (plan.BASELINE, plan.RANGE169) or any(v is not None for v in rules):
            raise ValueError("Invalid policy profile or unexpected search settings")

    @property
    def agent_id(self):
        # Both agentId and modelVersion are keys in the Java evaluator.
        return f"{self.profile}-G{self.generation}-{_digest(vars(self))}"


class ModelRegistry:
    def __init__(self):
        self._models = {}

    def __iter__(self):
        return iter(self._models)

    @classmethod
    def from_release(cls, root):
        registry = cls()
        for item in _lock()["runs"]:
            folder = root / item["directory"]
            _check_file(folder / "run.json", item["runSha256"])
            _register(registry, folder, item)
        return registry

    def add(self, key: ModelKey, folder: Path, probes_sha256: str):
        if not isinstance(key, ModelKey) or key in self._models:
            raise ValueError(f"Invalid or duplicate model key: {key}")
        _require_sha(probes_sha256)
        self._models[key] = (folder.resolve(), probes_sha256)

    def descriptor(self, key: ModelKey, job_root: Path):
        """Recheck the original bytes at use time, even for an already verified model."""
        if key not in self._models:
            raise ValueError(f"Unknown model: {key}")
        if key.profile == "sog-hunl-v1":
            raise ValueError("SoG models cannot use the P1 evaluator")
        folder, probes = self._models[key]
        graph = folder / "model.onnx"
        _check_file(graph, key.model_sha256)
        _check_file(folder / "probes.json", probes)
        return {"agentId": key.agent_id, "modelVersion": key.agent_id, "modelSha256": key.model_sha256,
                "file": graph.relative_to(job_root.resolve()).as_posix()}


def _register(registry, root, entry):
    """Bind all published generations, including both G40s, to their own checkpoints."""
    for model in entry["models"]:
        key = ModelKey(entry["experimentId"], entry["policyProfile"], model["generation"], model["modelSha256"])
        folder = root / "generations" / plan.generation(key.generation)
        point = folder / "checkpoint.json"
        _check_file(point, model["checkpointSha256"])
        checkpoint = plan.read_json(point)
        if (checkpoint["generation"] != key.generation or checkpoint["runSha256"] != entry["runSha256"]
                or checkpoint["tensorSha256"] != model["tensorSha256"]
                or checkpoint["schemas"] != runtime.SCHEMAS
                or checkpoint["files"]["model.onnx"] != key.model_sha256
                or checkpoint["files"]["probes.json"] != model["probesSha256"]):
            raise ValueError(f"{point}: locked model differs from checkpoint")
        registry.add(key, folder, model["probesSha256"])


def _identity(entry):
    winner = next(m for m in entry["models"] if m["generation"] == entry["candidateGeneration"])
    return {**{k: entry[k] for k in ("experimentId", "policyProfile", "runSha256", "selectionSha256")},
            "checkpointSha256": entry["tipCheckpointSha256"], "generation": winner["generation"],
            "modelSha256": winner["modelSha256"]}


def check_reference(source, identity):
    """Called after competition.inspect. A relocated release must still match its pins."""
    entry = _lock()["runs"][0]
    if source in (path.resolve() for path in protected_roots()) or identity["experimentId"] in protected_ids():
        if identity != _identity(entry):
            raise ValueError(f"{source}: changed historical reference")
        registry = ModelRegistry()
        _register(registry, source, entry)
        for key in registry:
            registry.descriptor(key, source)


def _inspect(folder, entry):
    from . import competition

    _check_file(folder / "run.json", entry["runSha256"])
    run = plan.read_json(folder / "run.json")
    environment = run["environment"]
    if (environment["schemas"] != runtime.SCHEMAS or environment["protocol"] != "PB1"
            or environment["java"]["revision"] != entry["trainingRevision"]
            or environment.get("policyProfile", plan.BASELINE) != entry["policyProfile"]
            or any(run["plan"]["evaluation"][k] != seed for k, seed in entry["reservedSeeds"].items())):
        raise ValueError(f"{folder}: incompatible run or reserved seeds")
    _check_file(folder / "metrics.ndjson", entry["metricsSha256"])
    if competition.inspect(folder, run) != _identity(entry):
        raise ValueError(f"{folder}: incorrect release identity, checkpoint chain or selection")
    return run


def _check_candidate(root, entries, runs):
    from . import competition

    baseline, challenger = entries
    folder = root / challenger["directory"]
    old, new = (competition.deals(run["plan"], plan.series_configs(run["plan"])) for run in runs)
    reference = runs[1]["reference"]
    if (old.keys() & new.keys() or old != reference["reservedSeeds"]
            or reference["identity"] != _identity(baseline)
            or reference["source"].replace("\\", "/") != "../" + baseline["directory"]):
        raise ValueError(f"{folder}: invalid reference or overlapping deals")
    path = folder / "candidate.json"
    _check_file(path, challenger["candidateSha256"])
    candidate = plan.read_json(path)
    winner = next(m for m in challenger["models"] if m["generation"] == challenger["candidateGeneration"])
    expected = {**_identity(challenger), **challenger["reservedSeeds"], "reference": _identity(baseline),
                "tensorSha256": winner["tensorSha256"], "schemaVersion": 1, "status": "AWAITING_P1_8"}
    if any(candidate[k] != value for k, value in expected.items()):
        raise ValueError(f"{path}: inconsistent candidate")
    for name, sha in candidate["artifacts"].items():
        _check_file(folder / name, sha)


def verify_baseline(root):
    """Audit the original archives. Only the Java inference verifier is allowed to run."""
    from . import history

    lock = _lock()
    entries = lock["runs"]
    root = root.resolve()
    folders = [root / item["directory"] for item in entries]
    missing = [str(folder) for folder in folders if not (folder / "run.json").is_file()]
    if missing:
        raise ValueError(f"BLOCKED_ARTIFACTS: missing archives: {', '.join(missing)}")
    registry = ModelRegistry.from_release(root)
    runs = [_inspect(folder, entry) for folder, entry in zip(folders, entries)]
    _check_candidate(root, entries, runs)
    models = []
    for key in registry:
        descriptor = registry.descriptor(key, root)
        runtime.java("verify", str(root / descriptor["file"]), key.agent_id, key.model_sha256)
        models.append(descriptor)
    reports = [{**_identity(entry), "trainingRevision": entry["trainingRevision"], **history.verify(folder, run)}
               for folder, entry, run in zip(folders, entries, runs)]
    return {"status": "VERIFIED", "sourceRevision": lock["sourceRevision"],
            "release": lock["release"], "runs": reports, "models": models}
