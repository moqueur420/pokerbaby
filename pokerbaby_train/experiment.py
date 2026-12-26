"""Prepare immutable PB1 plans and exercise the training environment on short runs."""

import json
import os
from pathlib import Path
import uuid

from . import plan
from .plan import read_json
from .runtime import doctor, file_sha, java


def _write(path, data):
    text = json.dumps(data, ensure_ascii=False, sort_keys=True, indent=2, allow_nan=False)
    with path.open("x", encoding="utf-8", newline="\n") as out:
        out.write(text + "\n")


def _layout(schedule):
    groups = []
    for k, name, _ in schedule:
        if k == len(groups):
            groups.append([])
        groups[k].append({"seriesId": name, "config": f"configs/{name}.json", "directory": f"series/{name}"})
    return groups


def _prepare(path, config, expanded, schedule, environment):
    (path / "configs").mkdir()
    for _, name, fields in schedule:
        _write(path / "configs" / f"{name}.json", fields)
    run = {"experimentId": str(uuid.uuid4()), "config": config, "plan": expanded,
           "environment": environment, "series": _layout(schedule)}
    _write(path / "run.json", run)
    return run


def _verify(path, run, expanded, schedule, environment):
    if run["plan"] != expanded or run["series"] != _layout(schedule):
        raise ValueError("run.json: plan or series changed")
    for key in ("codeSha256", "buildSha256", "libraries", "python", "java", "device", "hardware",
                "schemas", "os", "determinism"):
        if run["environment"][key] != environment[key]:
            raise ValueError(f"run.json: environment.{key} changed")
    for _, name, fields in schedule:
        if read_json(path / "configs" / f"{name}.json") != fields:
            raise ValueError(f"configs/{name}.json: series changed")


def _publish(path, k, network, optimizer, shuffle, metrics, run_sha):
    import torch
    from .policy import export, tensor_sha

    name = plan.generation(k)
    folder = path / "generations"
    folder.mkdir(exist_ok=True)
    # A complete, contiguous Gk directory is the commit, including the consumed series.
    # An interrupted export leaves no visible generation or extra optimizer update.
    staging = folder / f".pending-{uuid.uuid4()}"
    staging.mkdir()
    try:
        export(network, staging)
        state = staging / "state.pt"
        torch.save({"network": network.state_dict(), "optimizer": optimizer.state_dict(),
                    "shuffle": shuffle.get_state()}, state)
        saved = torch.load(state, weights_only=True, map_location="cpu")
        if not all(torch.equal(value.cpu(), saved["network"][key]) for key, value in network.state_dict().items()):
            raise RuntimeError(f"{name}: checkpoint verification failed")
        checkpoint = {
            "generation": k, "runSha256": run_sha, "tensorSha256": tensor_sha(network),
            "files": {p.name: file_sha(p) for p in staging.iterdir()}, "metrics": metrics,
        }
        _write(staging / "checkpoint.json", checkpoint)
        staging.rename(folder / name)
    except BaseException:
        # Clean up only files belonging to this unpublished attempt.
        for file in ("model.onnx", "probes.json", "state.pt", "checkpoint.json"):
            (staging / file).unlink(missing_ok=True)
        if staging.exists():
            staging.rmdir()
        raise
    return checkpoint


def _restore(path, network, optimizer, shuffle, run_sha):
    import torch
    from .policy import tensor_sha

    folder = path / "generations"
    numbers = sorted(int(p.name[1:]) for p in folder.glob("G*") if p.name[1:].isdigit())
    if numbers != list(range(len(numbers))):
        raise ValueError("Missing generation in checkpoint sequence")
    checkpoints = []
    for k in numbers:
        directory = folder / plan.generation(k)
        checkpoint = read_json(directory / "checkpoint.json")
        if checkpoint["runSha256"] != run_sha or checkpoint["generation"] != k:
            raise ValueError(f"{directory}: wrong run or generation")
        for file in ("model.onnx", "probes.json", "state.pt"):
            if file_sha(directory / file) != checkpoint["files"][file]:
                raise ValueError(f"{directory / file}: checksum mismatch")
        checkpoints.append(checkpoint)
    if checkpoints:
        state = torch.load(directory / "state.pt", weights_only=True, map_location="cpu")
        network.load_state_dict(state["network"])
        optimizer.load_state_dict(state["optimizer"])
        shuffle.set_state(state["shuffle"])
        if tensor_sha(network) != checkpoints[-1]["tensorSha256"]:
            raise ValueError("Restored tensors differ from checkpoint")
    return checkpoints


def _job(run, k, checkpoints):
    models = []
    for checkpoint in checkpoints[-(1 + run["plan"]["opponents"]["maxPrevious"]):]:
        name = plan.generation(checkpoint["generation"])
        models.append({"agentId": name, "modelVersion": name, "file": f"generations/{name}/model.onnx",
                       "modelSha256": checkpoint["files"]["model.onnx"]})
    return {"experimentId": run["experimentId"], "iteration": k, "simulation": run["plan"]["simulation"],
            "models": models, "series": run["series"][k]}


def _collect(path, job, resume):
    from .experience import read_series

    file = path / f"iteration-{job['iteration']:04d}.json"
    if resume and file.exists():
        if read_json(file) != job:
            raise ValueError(f"{file}: changed iteration or model")
    else:
        _write(file, job)
    java("resume" if resume else "run", str(file))
    models = {model["agentId"]: model for model in job["models"]}
    trajectories, summaries, run_ids = [], {}, set()
    for series in job["series"]:
        directory = path / series["directory"]
        config = read_json(path / series["config"])
        samples, summary = read_series(directory, config, models, run_ids)
        trajectories.extend(samples)
        summaries[series["seriesId"]] = summary
    return trajectories, summaries


def _train(path, run, resume):
    import torch
    from .policy import make_network
    from .update import update

    settings = run["plan"]
    network = make_network(settings["streams"]["init"], run["environment"]["device"])
    shuffle = torch.Generator(device="cpu").manual_seed(int(settings["streams"]["shuffle"]))
    optimizer = torch.optim.Adam(network.parameters(), lr=settings["ppo"]["learningRate"])
    run_sha = file_sha(path / "run.json")
    checkpoints = _restore(path, network, optimizer, shuffle, run_sha) if resume else []
    if not checkpoints:
        checkpoints.append(_publish(path, 0, network, optimizer, shuffle, None, run_sha))
    for k in range(len(checkpoints) - 1, settings["iterations"]):
        job = _job(run, k, checkpoints)
        samples, summaries = _collect(path, job, resume)
        metrics = update(network, optimizer, shuffle, samples, settings["ppo"])
        metrics.update(iteration=k, hands=sum(row["hands"] for row in summaries.values()), series=summaries)
        checkpoints.append(_publish(path, k + 1, network, optimizer, shuffle, metrics, run_sha))
        print(f"G{k} -> G{k + 1}: {metrics['hands']} hands, {metrics['decisions']} trainable decisions", flush=True)
    # Regenerating the log from committed checkpoints also covers interruption after publication.
    temp = path / ".metrics.tmp"
    with temp.open("w", encoding="utf-8", newline="\n") as out:
        for checkpoint in checkpoints[1:]:
            out.write(json.dumps(checkpoint["metrics"], sort_keys=True, allow_nan=False) + "\n")
    os.replace(temp, path / "metrics.ndjson")
    return {"generation": len(checkpoints) - 1, "hands": sum(c["metrics"]["hands"] for c in checkpoints[1:]),
            "tensorSha256": checkpoints[-1]["tensorSha256"]}


def execute(command, path, config_file=None):
    resume = command == "resume"
    if resume:
        run = read_json(path / "run.json")
        config = run["config"]
    else:
        config = read_json(config_file)
    expanded = plan.expand(config)
    if command != "plan" and expanded["evaluation"]["profile"] != "off":
        raise ValueError("evaluation: paired-v1 requires P1.8. Use plan to prepare it or train with smoke.json")
    schedule = list(plan.series_configs(expanded))
    if not resume and path.exists() and (not path.is_dir() or any(path.iterdir())):
        raise ValueError(f"out: {path} is not empty. Use resume --run for an existing experiment")
    environment = doctor(expanded["device"], path)
    from filelock import FileLock, Timeout

    try:
        with FileLock(path / ".training.lock", timeout=0):
            if resume:
                _verify(path, run, expanded, schedule, environment)
            else:
                if any(p.name != ".training.lock" for p in path.iterdir()):
                    raise ValueError("out: directory is occupied")
                run = _prepare(path, config, expanded, schedule, environment)
            result = {"experimentId": run["experimentId"], "device": environment["device"],
                      "series": len(schedule), "run": str(path / "run.json")}
            if "fallbackReason" in environment:
                result["fallbackReason"] = environment["fallbackReason"]
            if command != "plan":
                result.update(_train(path, run, resume))
            return result
    except Timeout as exc:
        raise ValueError(f"out: {path} is busy") from exc
