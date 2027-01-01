"""Prepare immutable PB1 plans and advance one verified generation at a time."""

from itertools import chain
import math
import shutil
from time import perf_counter
import uuid

from . import competition, plan, registry, selection, series
from .checkpoints import Archive, generators, metric_line, write_json
from .plan import read_json
from .runtime import doctor, file_sha, peak_memory, project_revision, writable_directory


def _prepare(path, config, expanded, schedule, controls, environment, reference):
    revision = project_revision(environment["java"]["revision"])
    (path / "configs").mkdir()
    for _, name, fields in chain(schedule, controls):
        write_json(path / "configs" / f"{name}.json", fields)
    run = {"experimentId": str(uuid.uuid4()), "gitRevision": revision, "config": config, "plan": expanded,
           "environment": environment, "series": series.layout(schedule),
           "selection": series.layout(controls, selection=True)}
    if reference:
        run["reference"] = reference
    write_json(path / "run.json", run)
    return run


def _verify(path, run, expanded, schedule, controls, environment):
    if (run["plan"] != expanded or run["series"] != series.layout(schedule)
            or run["selection"] != series.layout(controls, selection=True)):
        raise ValueError("run.json: plan or series changed")
    missing = object()
    for key in ("codeSha256", "buildSha256", "libraries", "python", "java", "device", "hardware",
                "schemas", "os", "architecture", "determinism", "protocol", "onnxOpset", "cudaRuntime",
                "policyProfile"):
        if run["environment"].get(key, missing) != environment.get(key, missing):
            raise ValueError(f"run.json: environment.{key} changed")
    for _, name, fields in chain(schedule, controls):
        if read_json(path / "configs" / f"{name}.json") != fields:
            raise ValueError(f"configs/{name}.json: series changed")


def _check_space(path, settings, completed=0):
    """Estimate the remaining volume from P1.7, then refine after ten updates."""
    total = settings["iterations"]
    evaluation = settings["evaluation"]
    control_hands = 2 * len(plan.BOTS) * evaluation["selectionPairsPerBot"]
    hands = 2 * settings["pairsPerIteration"] * total + (total // evaluation["everyIterations"] + 1) * control_hands
    written = 0
    # 3.19 GB for the baseline, plus room for the larger graph and Adam.
    forecast = hands * 6000 + (total + 1) * 3_000_000
    if completed:
        written = sum(file.stat().st_size for file in path.rglob("*") if file.is_file())
        forecast = math.ceil(written * total / completed)
    needed = math.ceil(1.2 * (forecast - written))
    available = shutil.disk_usage(path).free
    if available < needed:
        raise OSError(f"{path}: need {needed} free bytes to finish, available {available}")
    return {"forecastBytes": forecast, "writtenBytes": written, "freeBytes": available}


def _train(path, run, resume):
    import torch
    from .policy import make_network
    from .update import update

    settings = run["plan"]
    device = run["environment"]["device"]
    network = make_network(settings["streams"]["init"], device, settings.get("policyProfile", plan.BASELINE))
    shuffle = torch.Generator(device="cpu").manual_seed(int(settings["streams"]["shuffle"]))
    optimizer = torch.optim.Adam(network.parameters(), lr=settings["ppo"]["learningRate"])
    archive = Archive(path, run)
    run_ids, scores = set(), []

    def check_collection(k, checkpoint):
        # The pool contains Gk and its predecessors until Gk+1 is accepted.
        if str(k) in run["selection"]:
            scores.append(selection.evaluate(path, run, k, archive.pool, run_ids, resume, committed=True))
        task = series.job(run, k, archive.pool)
        _, _, receipt, _ = series.collect(path, task, resume, settings, run_ids, verify=True)
        if (checkpoint["receiptSha256"] != file_sha(receipt)
                or checkpoint["consumedSeries"] != read_json(receipt)["series"]):
            raise ValueError(f"{receipt}: consumed series or checksum mismatch")

    if resume:
        archive.restore(network, optimizer, shuffle, check_collection)
    if archive.generation < 0:
        archive.publish(network, optimizer, shuffle)
    for k in range(archive.generation, settings["iterations"] + 1):
        if k == 10 and k < settings["iterations"] and "reference" in run:
            estimate = _check_space(path, settings, completed=k)
            print(f"Storage after G10: {estimate}", flush=True)
        if str(k) in run["selection"]:
            scores.append(selection.evaluate(path, run, k, archive.pool, run_ids, resume))
            board = {"scores": scores, "candidate": selection.best(scores)}
            write_json(path / "selection.json", board, replace=True)
        if k == settings["iterations"]:
            break
        task = series.job(run, k, archive.pool)
        samples, summaries, receipt, performance = series.collect(path, task, resume, settings, run_ids)
        if device == "cuda":
            torch.cuda.reset_peak_memory_stats()
        started = perf_counter()
        metrics = update(network, optimizer, shuffle, samples, settings["ppo"])
        if settings["planVersion"] == 2:
            steps = {int(state["step"].item()) for state in optimizer.state.values()}
            expected = settings["ppo"]["epochs"] * math.ceil(metrics["decisions"] / settings["ppo"]["miniBatchSize"])
            if len(steps) != 1 or len(optimizer.state) != len(list(network.parameters())):
                raise ValueError("inconsistent Adam state")
            metrics["adamSteps"] = expected
            metrics["totalAdamSteps"] = steps.pop()
            if metrics["totalAdamSteps"] != archive.adam_steps + expected:
                raise ValueError("unexpected number of Adam steps")
        performance["trainingSeconds"] = perf_counter() - started
        hands = sum(row["hands"] for row in summaries.values())
        performance.update(handsPerSecond=hands / performance["collectionSeconds"], peakMemoryBytes=peak_memory())
        if device == "cuda":
            performance["cudaPeakAllocatedBytes"] = torch.cuda.max_memory_allocated()
        metrics.update(iteration=k, hands=hands, series=summaries, performance=performance,
                       rewardBB=sum(row["netA"] for row in summaries.values()) / settings["table"]["bigBlind"],
                       inputSha256=series.input_sha(samples))
        del samples
        archive.publish(network, optimizer, shuffle, metrics, receipt)
        # Rebuilt from the checkpoint chain on resume, including a crash before this append.
        with (path / "metrics.ndjson").open("a", encoding="utf-8", newline="\n") as log:
            log.write(metric_line(metrics))
        print(f"G{k} -> G{k + 1}: {hands} hands, {metrics['decisions']} trainable decisions", flush=True)
    result = {"generation": archive.generation, "hands": archive.hands, "tensorSha256": archive.tensor_sha}
    if scores:
        result.update(selectionHands=sum(row["hands"] for row in scores), candidate=selection.best(scores))
    return result


def execute(command, path, config_file=None, *, reference_run=None):
    reported_path = str(path / "run.json")
    path = writable_directory(path)
    resume = command == "resume"
    if resume:
        run = read_json(path / "run.json")
        config = run["config"]
        if "reference" in run:
            reference_run = path / run["reference"]["source"]
    else:
        config = read_json(config_file)
    expanded = plan.expand(config)
    schedule = list(plan.series_configs(expanded))
    controls = list(plan.selection_configs(expanded))
    if not resume and path.exists() and (not path.is_dir() or any(path.iterdir())):
        raise ValueError(f"out: {path} is not empty. Use resume --run for an existing experiment")
    reference = competition.reference(path, expanded, schedule, reference_run)
    if resume and reference != run.get("reference"):
        raise ValueError("run.json: reference identity or deal registry changed")
    if not resume or "gitRevision" in run:
        registry.check_seeds(expanded, schedule)
    from filelock import FileLock, Timeout

    lock = path / ".training.lock"
    if resume:
        # FileLock truncates its target. A restored run must own it and its output directories.
        outputs = (lock, path / "generations", path / "series", path / "selection", path / "diagnostics")
        if any(p.is_symlink() or p.is_junction() for p in outputs) or (lock.exists() and lock.stat().st_nlink > 1):
            raise ValueError(f"{path}: linked training lock or output directory")
    path.mkdir(parents=True, exist_ok=True)
    try:
        with FileLock(lock, timeout=0):
            if not resume and any(p.name != ".training.lock" for p in path.iterdir()):
                raise ValueError("out: directory is occupied")
            if reference and not (path / "current.json").exists():
                print(f"Storage before training: {_check_space(path, expanded)}", flush=True)
            environment = doctor(expanded["device"], path, expanded.get("policyProfile", plan.BASELINE))
            if resume:
                if run != read_json(path / "run.json"):
                    raise ValueError("run.json changed while acquiring the lock")
                _verify(path, run, expanded, schedule, controls, environment)
                # After the exact codeSha256 check this is necessarily a plan from this trainer.
                if "gitRevision" not in run:
                    raise ValueError("run.json: gitRevision missing. Resume older plans from their original revision")
                if run["gitRevision"] != project_revision(environment["java"]["revision"]):
                    raise ValueError("run.json: gitRevision changed")
            else:
                run = _prepare(path, config, expanded, schedule, controls, environment, reference)
            result = {"experimentId": run["experimentId"], "device": environment["device"],
                      "series": len(schedule), "run": reported_path}
            if "fallbackReason" in environment:
                result["fallbackReason"] = environment["fallbackReason"]
            if command == "plan":
                return result
            # A sealed run is read-only. Even rebuilding the metrics log would
            # overwrite a file listed in candidate.json.
            sealed = reference and (path / "candidate.json").exists()
            if not sealed:
                with generators(expanded["streams"]["init"], environment["device"]):
                    result.update(_train(path, run, resume))
            if reference:
                from .diagnostics import publish
                result.update(publish(path, run))
            return result
    except Timeout as exc:
        raise ValueError(f"out: {path} is busy") from exc
