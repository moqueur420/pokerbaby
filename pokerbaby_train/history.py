"""Verify sealed P1 experience after competition.inspect, without restoring a trainer."""

from collections import deque
import csv

from . import plan, series
from .checkpoints import check_files
from .plan import read_json
from .runtime import SCHEMAS, file_sha


def _selection(root, run, k, pool, ids):
    task = series.job(run, k, pool, selection=True)
    folder = root / "selection" / plan.generation(k)
    report = read_json(folder / "report.json")
    graph = task["models"][0]["modelSha256"]
    with (folder / "pairs.csv").open(encoding="utf-8", newline="") as stream:
        rows = csv.reader(stream)
        next(rows, None)  # competition.inspect already checked the header and the score.

        def verify_end(entry, end):
            expected = [graph, entry["agentB"], entry["seed"]]
            expected.extend(str(end[key]) for key in ("unit", "leg", "bigBlind", "netA", "netB"))
            if next(rows, None) != expected:
                raise ValueError(f"{folder}: pairs.csv differs from sealed payouts")

        samples, summaries, receipt, _ = series.collect(
            root, task, False, run["plan"], ids, verify=True, replay=True, on_end=verify_end)
        if (samples or next(rows, None) is not None or summaries != report["series"]
                or file_sha(receipt) != report["receiptSha256"]):
            raise ValueError(f"{folder}: selection differs from sealed experience")
    return sum(s["hands"] for s in summaries.values())


def _training(root, run, k, pool, ids, point, row):
    task = series.job(run, k, pool)
    samples, summaries, receipt, _ = series.collect(
        root, task, False, run["plan"], ids, verify=True, replay=True)
    if (file_sha(receipt) != point["receiptSha256"] or read_json(receipt)["series"] != point["consumedSeries"]):
        raise ValueError(f"{receipt}: checkpoint receipt mismatch")
    hands = sum(s["hands"] for s in summaries.values())
    if (row != point["metrics"] or row["iteration"] != k or row["series"] != summaries
            or row["hands"] != hands or row["decisions"] != sum(s["trainableDecisions"] for s in summaries.values())
            or row["rewardBB"] != sum(s["netA"] for s in summaries.values()) / run["plan"]["table"]["bigBlind"]):
        raise ValueError(f"iteration {k}: metrics differ from sealed experience")
    if series.input_sha(samples) != row["inputSha256"]:
        raise ValueError(f"iteration {k}: inputSha256 mismatch")
    return hands


def verify(root, run):
    """Recompute every input hash and reconcile every selection payout with PB1."""
    settings = run["plan"]
    pool = deque(maxlen=settings["opponents"]["maxPrevious"] + 1)
    ids = set()
    training = selection = 0
    with (root / "metrics.ndjson").open(encoding="utf-8") as metrics:
        for k in range(settings["iterations"] + 1):
            name = plan.generation(k)
            folder = root / "generations" / name
            point = read_json(folder / "checkpoint.json")
            check_files(folder, point)
            opponents = [s["agentB"] for s in run["series"][k]] if k < settings["iterations"] else []
            if point["schemas"] != SCHEMAS or point["opponents"] != opponents:
                raise ValueError(f"{folder}: incompatible schemas or opponents")
            # Gk seals iteration k-1. Only add Gk to the pool after reading that iteration.
            if k:
                row = plan.decode_json(next(metrics, ""))
                training += _training(root, run, k - 1, pool, ids, point, row)
            elif point["metrics"] is not None or point["receiptSha256"] is not None or point["consumedSeries"]:
                raise ValueError(f"{folder}: G0 cannot contain a training receipt or metrics")
            pool.append({"agentId": name, "modelVersion": name, "file": f"generations/{name}/model.onnx",
                         "modelSha256": point["files"]["model.onnx"]})
            if str(k) in run["selection"]:
                selection += _selection(root, run, k, pool, ids)
        if metrics.read(1):
            raise ValueError("Unexpected trailing metrics")
    return {"trainingHands": training, "selectionHands": selection,
            "inputHashesRechecked": settings["iterations"], "series": len(ids)}
