"""One writer, immutable generation directories and a single atomic commit point."""

from collections import deque
from contextlib import contextmanager
import json
import os
import random
from pathlib import Path
from tempfile import TemporaryDirectory
from time import perf_counter
import uuid

from .plan import generation, read_json
from .runtime import file_sha, java


@contextmanager
def atomic_file(path):
    """Keep the previous file visible up to the final same-directory replacement."""
    temp = path.with_name(f".{path.name}.{uuid.uuid4()}.tmp")
    try:
        with temp.open("x", encoding="utf-8", newline="\n") as out:
            yield out
            out.flush()
            os.fsync(out.fileno())
        os.replace(temp, path)
    finally:
        temp.unlink(missing_ok=True)


def write_json(path, data, *, replace=False):
    if not replace and path.exists():
        raise ValueError(f"{path}: already exists")
    with atomic_file(path) as out:
        json.dump(data, out, ensure_ascii=False, sort_keys=True, indent=2, allow_nan=False)
        out.write("\n")


@contextmanager
def generators(seed, device):
    import torch

    original = random.getstate()
    try:
        with torch.random.fork_rng(devices=[torch.cuda.current_device()] if device == "cuda" else []):
            random.seed(int(seed))
            torch.random.default_generator.manual_seed(int(seed))
            if device == "cuda":
                torch.cuda.manual_seed(int(seed))
            yield
    finally:
        random.setstate(original)


def _state(network, optimizer, shuffle):
    import torch

    saved = {"network": network.state_dict(), "optimizer": optimizer.state_dict(),
             "shuffle": shuffle.get_state(), "python": random.getstate(),
             "torch": torch.random.get_rng_state()}
    if next(network.parameters()).is_cuda:
        saved["cuda"] = torch.cuda.get_rng_state()
    return saved


def _check_state(expected, actual, key="state"):
    import torch

    if isinstance(expected, torch.Tensor):
        if expected.dtype != actual.dtype or not torch.equal(expected.cpu(), actual):
            raise ValueError(f"{key}: checkpoint tensor differs")
    elif isinstance(expected, dict) and expected.keys() == actual.keys():
        for name, value in expected.items():
            _check_state(value, actual[name], f"{key}.{name}")
    elif isinstance(expected, (list, tuple)) and len(expected) == len(actual):
        for i, value in enumerate(expected):
            _check_state(value, actual[i], f"{key}[{i}]")
    elif expected != actual:
        raise ValueError(f"{key}: checkpoint verification failed")


def load_state(path):
    import torch
    return torch.load(path, weights_only=True, map_location="cpu")


def check_files(directory, checkpoint):
    for name in ("model.onnx", "probes.json", "state.pt"):
        if file_sha(directory / name) != checkpoint["files"][name]:
            raise ValueError(f"{directory / name}: checksum mismatch")


class Archive:
    """Hold only model identities for the active pool and the list of accepted series IDs."""

    def __init__(self, path, run):
        self.root = path
        self.run = run
        self.folder = path / "generations"
        self.folder.mkdir(exist_ok=True)
        self.pointer = path / "current.json"
        self.run_sha = file_sha(path / "run.json")
        self.pool = deque(maxlen=1 + run["plan"]["opponents"]["maxPrevious"])
        self.generation = -1
        self.previous_sha = None
        self.consumed = []
        self.hands = 0
        self.adam_steps = 0

    def _identity(self, k):
        series = self.run["series"]
        plan = self.run["plan"]
        extra = {key: plan[key] for key in ("policyProfile", "encoding")} if plan["planVersion"] == 2 else {}
        return {**extra, "checkpointVersion": plan["planVersion"], "generation": k, "nextIteration": k, "runSha256": self.run_sha,
                "previousCheckpointSha256": self.previous_sha, "schemas": self.run["environment"]["schemas"],
                "opponents": [s["agentB"] for s in series[k]] if k < len(series) else []}

    def _record(self, checkpoint, digest):
        self.generation = checkpoint["generation"]
        self.previous_sha = digest
        self.consumed.extend(checkpoint["consumedSeries"])
        if self.generation:
            self.hands += checkpoint["metrics"]["hands"]
            if self.run["plan"]["planVersion"] == 2:
                self.adam_steps = checkpoint["metrics"]["totalAdamSteps"]
        name = generation(self.generation)
        self.pool.append({"agentId": name, "modelVersion": name, "file": f"generations/{name}/model.onnx",
                          "modelSha256": checkpoint["files"]["model.onnx"]})

    def _pointer(self):
        return {"experimentId": self.run["experimentId"], "generation": self.generation,
                "nextIteration": self.generation, "checkpointSha256": self.previous_sha,
                "consumedSeries": self.consumed}

    def restore(self, network, optimizer, shuffle, check_collection):
        import torch
        from .policy import tensor_sha

        pointer = read_json(self.pointer) if self.pointer.exists() else None
        last = pointer["generation"] if pointer is not None else -1
        if type(last) is not int or (pointer is not None and not 0 <= last <= self.run["plan"]["iterations"]):
            raise ValueError("current.json: invalid generation")
        numbers = sorted(int(p.name[1:]) for p in self.folder.glob("G*") if p.name[1:].isdigit())
        if numbers != list(range(last + 1)) and numbers != list(range(last + 2)):
            raise ValueError("Missing or unexpected generation in checkpoint sequence")
        if pointer is not None:
            with atomic_file(self.root / "metrics.ndjson") as log:
                for k in range(last + 1):
                    directory = self.folder / generation(k)
                    point = directory / "checkpoint.json"
                    checkpoint = read_json(point)
                    for key, value in self._identity(k).items():
                        if checkpoint[key] != value:
                            raise ValueError(f"{point}: {key} mismatch")
                    check_files(directory, checkpoint)
                    if k:
                        check_collection(k - 1, checkpoint)
                        log.write(metric_line(checkpoint["metrics"]))
                    self._record(checkpoint, file_sha(point))
                if self._pointer() != pointer:
                    raise ValueError("current.json: checkpoint checksum or consumed series mismatch")
                state = load_state(directory / "state.pt")
                network.load_state_dict(state["network"])
                optimizer.load_state_dict(state["optimizer"])
                shuffle.set_state(state["shuffle"])
                random.setstate(state["python"])
                torch.random.set_rng_state(state["torch"])
                if next(network.parameters()).is_cuda:
                    torch.cuda.set_rng_state(state["cuda"])
                if tensor_sha(network) != checkpoint["tensorSha256"]:
                    raise ValueError("Restored tensors differ from checkpoint")
                self.tensor_sha = checkpoint["tensorSha256"]
        if len(numbers) == last + 2:
            # Process died between directory rename and pointer replacement.
            # Preserve the unpublished directory, but never train from it.
            orphan = self.folder / generation(last + 1)
            saved = read_json(orphan / "checkpoint.json")
            if any(saved[key] != value for key, value in self._identity(last + 1).items()):
                raise ValueError(f"{orphan}: conflicting unpublished generation")
            orphan.rename(self.folder / f".unpublished-{uuid.uuid4()}")

    def publish(self, network, optimizer, shuffle, metrics=None, receipt=None):
        k = self.generation + 1
        name = generation(k)
        if file_sha(self.root / "run.json") != self.run_sha:
            raise ValueError("run.json: changed during training")
        for model in self.pool:
            if file_sha(self.root / model["file"]) != model["modelSha256"]:
                raise ValueError(f"{model['file']}: checksum mismatch")
        with TemporaryDirectory(prefix=".pending-", dir=self.folder) as temp:
            staging = Path(temp)
            checkpoint = self._stage(staging, network, optimizer, shuffle, metrics, receipt)
            digest = file_sha(staging / "checkpoint.json")
            staging.rename(self.folder / name)
        self._record(checkpoint, digest)
        self.tensor_sha = checkpoint["tensorSha256"]
        write_json(self.pointer, self._pointer(), replace=True)

    def _stage(self, staging, network, optimizer, shuffle, metrics, receipt):
        import torch
        from .policy import export, tensor_sha

        k = self.generation + 1
        name = generation(k)
        start = perf_counter()
        export(network, staging)
        if metrics is not None and self.run["plan"]["planVersion"] == 2:
            metrics["performance"]["exportSeconds"] = perf_counter() - start
        snapshot = _state(network, optimizer, shuffle)
        with (staging / "state.pt").open("xb") as out:
            torch.save(snapshot, out)
            out.flush()
            os.fsync(out.fileno())
        _check_state(snapshot, load_state(staging / "state.pt"))
        files = {p.name: file_sha(p) for p in staging.iterdir()}
        java("verify", str(staging / "model.onnx"), name, files["model.onnx"])
        checkpoint = {**self._identity(k), "tensorSha256": tensor_sha(network), "files": files,
                      "metrics": metrics, "receiptSha256": file_sha(receipt) if receipt else None,
                      "consumedSeries": read_json(receipt)["series"] if receipt else []}
        point = staging / "checkpoint.json"
        write_json(point, checkpoint)
        if read_json(point) != checkpoint:
            raise ValueError(f"{name}: checkpoint metadata differs")
        check_files(staging, checkpoint)
        return checkpoint


def metric_line(metrics):
    return json.dumps(metrics, sort_keys=True, allow_nan=False) + "\n"
