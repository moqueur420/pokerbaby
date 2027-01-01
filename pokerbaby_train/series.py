"""Bind a frozen generation to PB1 series, then validate the exact inputs used by PPO."""

import hashlib
import json
import struct
from functools import partial
from time import perf_counter

from . import plan
from .checkpoints import write_json
from .plan import read_json
from .runtime import file_sha, java


def layout(schedule, *, selection=False):
    groups = {}
    for k, name, fields in schedule:
        prefix = f"selection/G{k}/" if selection else ""
        entry = {key: fields[key] for key in ("seed", "agentA", "agentB", "units")}
        players = ["A", "B"] if entry["agentA"] == entry["agentB"] else ["A"]
        groups.setdefault(k, []).append({**entry, "seriesId": name, "config": f"configs/{name}.json",
                                         "directory": f"{prefix}series/{name}",
                                         "trainable": [] if selection else players})
    if selection:
        return {str(k): group for k, group in groups.items()}
    return list(groups.values())


def job(run, k, pool, *, selection=False):
    return {"experimentId": run["experimentId"], "iteration": k, "simulation": run["plan"]["simulation"],
            "purpose": "selection" if selection else "training",
            "models": [pool[-1]] if selection else list(pool),
            "series": run["selection"][str(k)] if selection else run["series"][k]}


def _assignments(path, task, settings):
    for series in task["series"]:
        config = read_json(path / series["config"])
        if config["agentA"] != plan.generation(task["iteration"]):
            raise ValueError(f"{series['seriesId']}: wrong training generation for agentA")
        expected = plan.config_for(settings, series["agentA"], series["agentB"], series["seed"], series["units"])
        if config != expected:
            raise ValueError(f"{series['config']}: differs from plan")
        yield series, config


def _receipt(path, file, assignments):
    series, checksums = [], {}
    for entry, _ in assignments:
        folder = path / entry["directory"]
        manifest = read_json(folder / "manifest.json")
        if manifest["status"] != "COMPLETED":
            raise ValueError(f"{entry['seriesId']}: unfinished series")
        series.append({"seriesId": entry["seriesId"], "runId": manifest["runId"]})
        # checkpoint.json authenticates the last block and every earlier link.
        checksums[entry["seriesId"]] = {name: file_sha(folder / name) for name in
                                       ("checkpoint.json", "manifest.json", "summary.json", "results.sha256")}
    return {"jobSha256": file_sha(file), "series": series, "checksums": checksums}


def collect(path, task, resume, settings, run_ids, *, verify=False, replay=False, on_end=None):
    """Validate all series before releasing a single iteration to the optimizer."""
    from .experience import read_series

    assignments = list(_assignments(path, task, settings))
    k = task["iteration"]
    training = task["purpose"] == "training"
    file = path / (f"iteration-{k:04d}.json" if training else f"selection-{k:04d}.json")
    receipt = file.with_suffix(".collected.json")
    committed = verify or replay or receipt.exists()
    if committed or (resume and file.exists()):
        if read_json(file) != task:
            raise ValueError(f"{file}: changed iteration or model")
    else:
        write_json(file, task)
    started = perf_counter()
    saved = read_json(receipt) if committed else None
    # A JSON null in an existing receipt must never switch verification to a new run.
    if committed and not isinstance(saved, dict):
        raise ValueError(f"{receipt}: expected a collection receipt")
    if saved is None:
        stats = json.loads(java("resume" if resume else "run", str(file)))
    fingerprint = _receipt(path, file, assignments)
    if saved is not None:
        for key, value in fingerprint.items():
            if saved[key] != value:
                raise ValueError(f"{receipt}: {key} mismatch in previously collected series")
    models = {model["agentId"]: model for model in task["models"]}
    trajectories, summaries = [], {}
    hashes_only = verify and not replay
    for series, config in assignments:
        expected = {"experimentId": task["experimentId"], "seriesId": series["seriesId"],
                    "iteration": str(k), "purpose": task["purpose"]}
        callback = partial(on_end, series) if on_end is not None else None
        samples, summary = read_series(path / series["directory"], config, models, run_ids,
                                       expected, series["trainable"], callback, hashes_only)
        trajectories.extend(samples)
        summaries[series["seriesId"]] = {
            **summary, "opponentId": config["agentB"], "rewardBB": summary["netA"] / config["bigBlind"],
            "trainableDecisions": sum(len(steps) for steps, _ in samples)}
    if saved is None:
        performance = {"collectionSeconds": perf_counter() - started,
                       "javaHeapPoolPeakBytes": stats["heapPoolPeakBytes"]}
        write_json(receipt, {**fingerprint, "performance": performance})
    else:
        performance = saved["performance"]
    return trajectories, summaries, receipt, performance


def input_sha(trajectories):
    """Hash the unshuffled inputs. Independent runs have distinct PB1 run IDs."""
    digest = hashlib.sha256()
    for steps, reward in trajectories:
        digest.update(struct.pack("<Id", len(steps), reward))
        for step in steps:
            _, unit, leg, hand, decision, player = step["key"]
            digest.update(struct.pack("<qBqIc128f8?Bdd", unit, leg, hand, decision, player.encode(),
                                      *step["x"], *step["mask"], step["index"], step["logProb"], step["value"]))
    return digest.hexdigest()
