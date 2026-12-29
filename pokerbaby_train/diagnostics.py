"""Close a range169 run only after independent, read-only checks of its committed inputs."""

from collections import Counter, deque
from contextlib import suppress
import math

from . import competition, plan, policy, ranges, report, selection, series
from .checkpoints import check_files, load_state, write_json
from .plan import read_json
from .runtime import file_sha


def _training(root, run, generations, *, replay):
    """Verify the complete prefix and history of opponent assignments, block by block."""
    settings = run["plan"]
    pool = deque(maxlen=settings["opponents"]["maxPrevious"] + 1)
    ids = set()
    rows = []
    steps = 0
    counts = Counter()
    with (root / "metrics.ndjson").open(encoding="utf-8") as metrics:
        for k, point in enumerate(generations):
            name = plan.generation(k)
            folder = root / "generations" / name
            check_files(folder, point)
            pool.append({"agentId": name, "modelVersion": name, "file": f"generations/{name}/model.onnx",
                         "modelSha256": point["files"]["model.onnx"]})
            if str(k) in run["selection"]:
                selection.evaluate(root, run, k, pool, ids, False, committed=True)
            if k == settings["iterations"]:
                break
            task = series.job(run, k, pool)
            samples, summaries, receipt, _ = series.collect(root, task, False, settings, ids, verify=True, replay=replay)
            committed = generations[k + 1]
            row = plan.decode_json(next(metrics, ""))
            if (row != committed["metrics"] or row["iteration"] != k
                    or file_sha(receipt) != committed["receiptSha256"]
                    or read_json(receipt)["series"] != committed["consumedSeries"]):
                raise ValueError(f"{name}: unverified training receipt or metric")
            if replay and (summaries != row["series"] or series.input_sha(samples) != row["inputSha256"]):
                raise ValueError(f"{name}: training decisions differ from sealed experience")
            del samples
            for key, summary in summaries.items():
                opponent = summary["opponentId"]
                count = row["series"][key]["trainableDecisions"]
                if row["series"][key] != {**summary, "trainableDecisions": count}:
                    raise ValueError(f"{key}: inconsistent training summary")
                group = "self" if opponent == name else "bots" if opponent in plan.BOTS else "previous"
                counts[group] += summary["hands"]
            ppo = settings["ppo"]
            updates = ppo["epochs"] * math.ceil(row["decisions"] / ppo["miniBatchSize"])
            steps += updates
            if (row["hands"] != settings["pairsPerIteration"] * 2
                    or row["decisions"] != sum(s["trainableDecisions"] for s in row["series"].values())
                    or row["adamSteps"] != updates or row["totalAdamSteps"] != steps):
                raise ValueError(f"{name}: invalid hands, decisions or Adam step count")
            rows.append(row)
        if metrics.read(1):
            raise ValueError("Unexpected trailing metrics")
    return rows, dict(counts)


def _probe(root, run, generation, checkpoint, ids):
    folder = root / "generations" / plan.generation(generation)
    sha = checkpoint["files"]["model.onnx"]
    network = policy.make_network(0, "cpu", run["plan"]["policyProfile"]).eval()
    network.load_state_dict(load_state(folder / "state.pt")["network"])
    if policy.tensor_sha(network) != checkpoint["tensorSha256"]:
        raise ValueError(f"{folder}: restored tensors differ from checkpoint")
    observations = ranges.observed(root, run, generation, sha, ids)
    data = ranges.measure(folder, generation, sha, network, observations)
    if policy.tensor_sha(network) != checkpoint["tensorSha256"]:
        raise ValueError(f"{folder}: diagnostic changed network parameters")
    return data


def _summary(data):
    spots = data["scenarios"].values()
    sensitivity = max(s["classSensitivity"]["max"] for s in spots)
    return {"generation": data["generation"], "modelSha256": data["modelSha256"],
            "positions": len(spots) * len(ranges.PAIRS), "suitChecks": data["suitChecks"],
            "maxSpreadPP": max(s["maxSpreadPP"] for s in spots),
            "maxParityError": max(s["maxParityError"] for s in spots),
            "maxMeanError": max(s["meanError"] for s in spots),
            "maxNormalizationError": max(s["normalizationError"] for s in spots),
            "maxClassSensitivity": sensitivity, "classSignalDetected": sensitivity > 1e-6,
            "mismatches": 0}


def _candidate(root, run, identity, winner, point):
    files = ["training-report.md", "ranges.html", "diagnostics/checks.json", "metrics.ndjson"]
    for k in run["selection"]:
        files.extend([f"diagnostics/G{k}/ranges.json", f"selection/G{k}/report.json"])
    evaluation = run["plan"]["evaluation"]
    return {"schemaVersion": 1, **identity, "reference": run["reference"]["identity"],
            "tensorSha256": point["tensorSha256"], "selectionBB100": winner["bbPer100"],
            "finalSeed": evaluation["finalSeed"], "comparisonSeed": evaluation["comparisonSeed"],
            "status": "AWAITING_P1_8", "artifacts": {name: file_sha(root / name) for name in files}}


def publish(root, run):
    """An incomplete report can be rebuilt. A sealed one must verify without rewriting it."""
    try:
        return _publish(root, run)
    except (ValueError, KeyError, OSError, RuntimeError) as error:
        # A report failure must never compromise recovery or hide the cause
        # of an earlier write failure, including a full disk.
        if not (root / "candidate.json").exists():
            with suppress(OSError):
                (root / "diagnostics").mkdir(exist_ok=True)
                write_json(root / "diagnostics/checks.json", {"schemaVersion": 1,
                           "experimentId": run["experimentId"], "policyProfile": run["plan"]["policyProfile"],
                           "errors": [str(error)]}, replace=True)
        raise


def _publish(root, run):
    identity = competition.inspect(root, run)
    leaderboard = read_json(root / "selection.json")
    winner = leaderboard["candidate"]
    points = [read_json(root / "generations" / f"G{k}" / "checkpoint.json")
              for k in range(run["plan"]["iterations"] + 1)]
    chosen = points[winner["generation"]]
    final = root / "candidate.json"
    if final.exists():
        if read_json(final) != _candidate(root, run, identity, winner, chosen):
            raise ValueError("candidate.json: identity or artifact checksum mismatch")
        rows, _ = _training(root, run, points, replay=False)
        return {"generation": points[-1]["generation"], "hands": sum(m["hands"] for m in rows),
                "tensorSha256": points[-1]["tensorSha256"], "candidate": winner,
                "selectionHands": sum(s["hands"] for s in leaderboard["scores"])}

    print("Verifying training and selection blocks before publication", flush=True)
    metrics, groups = _training(root, run, points, replay=True)
    audit = ranges.verify_encoding(policy.make_network(0, "cpu", plan.RANGE169).encode)
    ids = set()
    diagnostics = []
    for score in leaderboard["scores"]:
        k = score["generation"]
        data = _probe(root, run, k, points[k], ids)
        data["experimentId"] = run["experimentId"]
        target = root / "diagnostics" / f"G{k}"
        target.mkdir(parents=True, exist_ok=True)
        write_json(target / "ranges.json", data, replace=True)
        diagnostics.append(data)
        print(f"Ranges G{k}: {len(data['scenarios']) * len(ranges.PAIRS)} positions checked", flush=True)

    checks = {"schemaVersion": 1, "experimentId": run["experimentId"], "policyProfile": plan.RANGE169,
              "checkIds": ["РД-02", "РД-03", "РД-06", "РД-07", "РД-09", "РД-13", "РД-14", "РД-15"],
              "encoding": audit, "generations": [_summary(data) for data in diagnostics],
              "training": {"series": sum(len(s) for s in run["series"]), "handsByOpponent": groups,
                           "hands": sum(groups.values()), "decisions": sum(m["decisions"] for m in metrics),
                           "maxOldLogProbError": max(m["maxOldLogProbError"] for m in metrics),
                           "maxOldValueError": max(m["maxOldValueError"] for m in metrics),
                           "inputHashesRechecked": len(metrics), "payoutMismatches": 0,
                           "adamSteps": metrics[-1]["totalAdamSteps"], "generations": len(points),
                           "exportProbes": 32 * len(points)},
              "selection": {"series": len(ids), "hands": sum(s["hands"] for s in leaderboard["scores"]),
                            "trainableDecisions": 0, "payoutMismatches": 0, "finalHands": 0},
              "streams": {"reference": len(run["reference"]["reservedSeeds"]),
                          "reserved": plan.reservations(run["plan"]), "unplannedOverlaps": 0},
              "reference": run["reference"]["identity"], "errors": []}
    write_json(root / "diagnostics/checks.json", checks, replace=True)
    report.write(root, run, leaderboard, metrics, diagnostics, checks)
    reference = competition.reference(root, run["plan"], list(plan.series_configs(run["plan"])),
                                      root / run["reference"]["source"])
    if reference != run["reference"] or competition.inspect(root, run) != identity:
        raise ValueError("Candidate inputs changed during aggregation")
    write_json(final, _candidate(root, run, identity, winner, chosen))
    return {}
