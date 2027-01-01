"""Read-only integrity and independent score checks for a completed selection."""

import csv
from itertools import chain
import os
from pathlib import Path

from . import plan, registry, series
from .plan import read_json
from .runtime import file_sha


def _check(condition, file, reason):
    if not condition:
        raise ValueError(f"{file}: {reason}")


def _score(root, run, k, sha):
    """Count both sides of each deal from CSV independently of the selector."""
    folder = root / "selection" / f"G{k}"
    file = folder / "pairs.csv"
    report = read_json(folder / "report.json")
    entries = run["selection"][str(k)]
    bb = run["plan"]["table"]["bigBlind"]
    net = hands = 0
    with file.open(encoding="utf-8", newline="") as source:
        rows = csv.reader(source)
        _check(next(rows, None) == ["modelSha256", "opponentId", "seed", "unit", "leg", "bigBlind", "netA", "netB"],
               file, "invalid header")
        for entry in entries:
            chips = 0
            for number in range(2 * entry["units"]):
                unit, leg = divmod(number, 2)
                row = next(rows, None)
                expected = [sha, entry["agentB"], entry["seed"], str(unit), str(leg), str(bb)]
                _check(row and len(row) == 8 and row[:6] == expected and int(row[6]) == -int(row[7]),
                       file, f"invalid pair {entry['agentB']}/{unit}/{leg}")
                chips += int(row[6])
                hands += 1
            summary = report["series"][entry["seriesId"]]
            _check(summary["hands"] == 2 * entry["units"] and summary["netA"] == chips
                   and summary["netB"] == -chips and summary["trainableDecisions"] == 0
                   and summary["opponentId"] == entry["agentB"], folder, "selection summary mismatch")
            net += chips
        _check(next(rows, None) is None, file, "extra hands")
    score = {"generation": k, "modelSha256": sha, "hands": hands,
             "netA": net, "bbPer100": 100 * net / (bb * hands)}
    _check(len(report["series"]) == len(entries) and report["seed"] == entries[0]["seed"]
           and report["pairsSha256"] == file_sha(file)
           and report["receiptSha256"] == file_sha(root / f"selection-{k:04d}.collected.json")
           and all(report[key] == value for key, value in score.items()), folder, "selection checksum or score mismatch")
    return score


def inspect(root, run):
    """Validate metadata and scores without restoring any tensors or touching a log."""
    settings = plan.expand(run["config"])
    schedule = list(plan.series_configs(settings))
    controls = list(plan.selection_configs(settings))
    _check(controls and settings == run["plan"] and series.layout(schedule) == run["series"]
           and series.layout(controls, selection=True) == run["selection"], root, "inconsistent selection plan")
    for _, name, config in chain(schedule, controls):
        file = root / "configs" / f"{name}.json"
        _check(read_json(file) == config, file, "series changed")
    run_sha = file_sha(root / "run.json")
    previous, scores, consumed = None, [], []
    last = settings["iterations"]
    for k in range(last + 1):
        folder = root / "generations" / f"G{k}"
        file = folder / "checkpoint.json"
        checkpoint = read_json(file)
        _check(checkpoint["generation"] == k and checkpoint["nextIteration"] == k
               and checkpoint["runSha256"] == run_sha and checkpoint["previousCheckpointSha256"] == previous
               and checkpoint["checkpointVersion"] == settings["planVersion"]
               and checkpoint.get("policyProfile") == settings.get("policyProfile")
               and checkpoint.get("encoding") == settings.get("encoding"), file, "broken checkpoint chain")
        previous = file_sha(file)
        consumed.extend(checkpoint["consumedSeries"])
        if str(k) in run["selection"]:
            sha = file_sha(folder / "model.onnx")
            _check(sha == checkpoint["files"]["model.onnx"], folder, "model checksum mismatch")
            scores.append(_score(root, run, k, sha))
    pointer = read_json(root / "current.json")
    _check(pointer == {"generation": last, "nextIteration": last, "consumedSeries": consumed,
                       "experimentId": run["experimentId"], "checkpointSha256": previous}
           and [s["seriesId"] for s in consumed] == [name for _, name, _ in schedule]
           and len({s["runId"] for s in consumed}) == len(schedule), root, "incomplete training")
    # Independent of the live selector. All entrants play the same number
    # of hands against each bot, so compare exact chips, then the earliest k.
    winner = min((score for score in scores if score["generation"] > 0),
                 key=lambda row: (-row["netA"], row["generation"]), default=None)
    _check(winner and read_json(root / "selection.json") == {"scores": scores, "candidate": winner},
           root, "selection.json does not match individual scores")
    return {"experimentId": run["experimentId"], "runSha256": run_sha, "checkpointSha256": previous,
            "policyProfile": settings.get("policyProfile", plan.BASELINE), "generation": winner["generation"],
            "modelSha256": winner["modelSha256"], "selectionSha256": file_sha(root / "selection.json")}


def deals(settings, schedule):
    deals = plan.reservations(settings)
    deals.update({fields["seed"]: name for _, name, fields in schedule})
    return deals


def reference(path, settings, schedule, source):
    needs_reference = settings["planVersion"] == 2 and settings["evaluation"]["profile"] != "off"
    if not needs_reference:
        if source is not None:
            raise ValueError("--reference-run is only valid for paired planVersion 2")
        return None
    if source is None:
        raise ValueError("paired planVersion 2 requires --reference-run")
    source = Path(source).resolve()
    target = path.resolve()
    if source.is_relative_to(target) or target.is_relative_to(source):
        raise ValueError("reference-run and out must be separate directories")
    original = read_json(source / "run.json")
    _check(original["config"]["planVersion"] == 1, source, "expected a P1.7 reference run")
    identity = inspect(source, original)
    registry.check_reference(source, identity)
    old = original["plan"]
    reserved = deals(old, plan.series_configs(old))
    for seed, name in deals(settings, schedule).items():
        if seed in reserved:
            raise ValueError(f"{name}: seed {seed} overlaps reference {reserved[seed]}")
    # Preserve portability when the two runs are moved together.
    location = os.path.relpath(source, target) if source.drive == target.drive else str(source)
    return {"source": location, "identity": identity, "reservedSeeds": reserved}
