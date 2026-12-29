"""Read-only acceptance of the two published P1.7.1 CPU profiles, outside CI.

Run with python tests/p1/verify_range_run.py --smoke DIR [--run DIR].
Use only the committed files. No imports from the training or selection code.
"""

import argparse
from collections import Counter
import csv
import hashlib
from itertools import product
import json
import math
from pathlib import Path

import onnx
import torch

BOTS = ("calling-v1", "random-v1", "tight-v1", "aggressive-v1", "heuristic-v1")
RANKS = "AKQJT98765432"


def check(ok, item):
    if not ok:
        raise ValueError(f"Failed verification of {item}")


def read(path):
    return json.loads(path.read_bytes())


def sha(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def checkpoint(folder, k, previous, run_sha, steps, shuffle):
    """Check ONNX, tensor bytes and the real step of every Adam parameter."""
    meta = read(folder / "checkpoint.json")
    check(meta["checkpointVersion"] == 2 and meta["policyProfile"] == "range169-v1"
          and meta["generation"] == k and meta["previousCheckpointSha256"] == previous
          and meta["runSha256"] == run_sha, folder)
    for name in ("model.onnx", "state.pt", "probes.json"):
        check(sha(folder / name) == meta["files"][name], folder / name)
    check(len(read(folder / "probes.json")) == 32, folder / "probes.json")
    graph = onnx.load(folder / "model.onnx", load_external_data=False)
    onnx.checker.check_model(graph)
    check(any(not op.domain and op.version == 18 for op in graph.opset_import)
          and all(not t.external_data for t in graph.graph.initializer), folder / "model.onnx")
    state = torch.load(folder / "state.pt", map_location="cpu", weights_only=True)
    check(torch.equal(state["shuffle"], shuffle.get_state()), (folder, "shuffle state"))
    tensors = state["network"]
    digest = hashlib.sha256()
    for name, tensor in tensors.items():
        check(bool(torch.isfinite(tensor).all()), (folder, name))
        digest.update(name.encode())
        digest.update(tensor.contiguous().numpy().tobytes())
    check(digest.hexdigest() == meta["tensorSha256"] and tensors["body.0.weight"].shape == (256, 297), folder)
    adam = state["optimizer"]["state"]
    check(len(adam) == (8 if k else 0) and all(t["step"].item() == steps for t in adam.values()), (folder, "Adam"))
    return meta


def results(folder):
    """Rebuild the digest over PB1 hand hashes in block order."""
    manifest = read(folder / "manifest.json")
    config = manifest["config"]
    digest = hashlib.sha256()
    size = 0
    for i in range(math.ceil(config["units"] / config["blockSize"])):
        data = (folder / f"blocks/{i}/hashes.bin").read_bytes()
        size += len(data)
        digest.update(data)
    check(size == config["units"] * 2 * 32 and
          digest.hexdigest() == (folder / "results.sha256").read_text().strip(), folder / "results.sha256")
    return manifest


def deals(root, run):
    """Compare actual PB1 seeds, including both unused evaluation reserves."""
    used = {}
    seen = set()
    groups = Counter()
    for k, entries in enumerate(run["series"]):
        for entry in entries:
            folder = root / entry["directory"]
            manifest = results(folder)
            config = manifest["config"]
            key, opponent = entry["seriesId"], config["agentB"]
            check(config == read(root / entry["config"]) and config["agentA"] == f"G{k}"
                  and manifest["status"] == "COMPLETED" and manifest["runId"] not in seen
                  and config["seed"] == entry["seed"] and entry["seed"] not in used, folder)
            seen.add(manifest["runId"])
            used[entry["seed"]] = key
            summary = read(folder / "summary.json")
            check(summary["netA"] == -summary["netB"] and summary["hands"] == 2 * config["units"], folder)
            group = "self" if opponent == f"G{k}" else "bots" if opponent in BOTS else "previous"
            groups[group] += summary["hands"]
    evaluation = run["plan"]["evaluation"]
    for name in ("selectionSeed", "finalSeed", "comparisonSeed"):
        if name in evaluation:
            check(evaluation[name] not in used, name)
            used[evaluation[name]] = name
    for entries in run["selection"].values():
        for entry in entries:
            manifest = results(root / entry["directory"])
            check(manifest["config"]["seed"] == entry["seed"] == evaluation["selectionSeed"]
                  and manifest["runId"] not in seen and manifest["status"] == "COMPLETED"
                  and entry["trainable"] == [], entry["seriesId"])
            seen.add(manifest["runId"])
    check(len(seen) == len(list(root.rglob("manifest.json"))), root)
    return used, groups


def observed(folder):
    """Reconstruct the first response from the opening action, without reading streetBets."""
    counts = Counter()
    totals = [Counter(), Counter()]
    for block in (folder / "series").glob("*/blocks/*/experience.ndjson"):
        opening = None
        actions = set()
        for line in block.read_bytes().splitlines():
            row = json.loads(line)
            if row["type"] == "end":
                stats = totals[row["seatA"]]
                stats.update(hands=1, netA=row["netA"], preflopHands=bool(actions),
                             vpipHands=bool(actions & {"CALL", "RAISE"}), pfrHands="RAISE" in actions)
                actions.clear()
                opening = None
                continue
            view = row["observation"]
            if view["street"] != "PREFLOP":
                continue
            if row["decisionIndex"] == 0:
                opening = row["action"]
            if row["player"] != "A":
                continue
            if not actions:
                if row["seat"] == 0:
                    spot = "BTN_FIRST"
                elif opening["type"] == "CALL":
                    spot = "BB_VS_LIMP"
                else:
                    spot = {200: "BB_VS_2BB", 300: "BB_VS_3BB"}.get(opening.get("to"))
                if spot:
                    a, b = sorted(view["holeCards"], key=lambda card: RANKS.index(card[0]))
                    hand = a[0] + b[0] + ("" if a[0] == b[0] else "s" if a[1] == b[1] else "o")
                    counts[spot, hand, row["model"]["index"]] += 1
            actions.add(row["action"]["type"])
        check(not actions and opening is None, block)
    return counts, totals


def ranges(file, model, folder):
    data = read(file)
    check(data["modelSha256"] == model and data["suitChecks"] == 192, file)
    counts, totals = observed(folder)
    for role, stats in zip(("BTN/SB", "BB"), totals, strict=True):
        position = data["positions"][role]
        check(stats["hands"] == 5000 and all(position[key] == value for key, value in stats.items())
              and position["bbPer100"] == stats["netA"] / 5000, (file, role))
    spots = data["scenarios"]
    check(set(spots) == {"BTN_FIRST", "BB_VS_LIMP", "BB_VS_2BB", "BB_VS_3BB"}, file)
    peak = 0.0
    for name, spot in spots.items():
        rows = spot["classes"]
        check(len(rows) == 169 and len(spot["mask"]) == 8, (file, name))
        for index, row in enumerate(rows):
            i, j = divmod(index, 13)
            hand = RANKS[min(i, j)] + RANKS[max(i, j)] + ("" if i == j else "s" if i < j else "o")
            check((row["index"], row["hand"], row["combinations"]) ==
                  (index, hand, 6 if i == j else 4 if i < j else 12), (file, name, hand))
            check(abs(sum(row["mean"]) - 1) <= 1e-6, (file, name, hand))
            obs = row["observed"]
            n = sum(obs["counts"])
            check(obs["decisions"] == n, (file, hand, "denominator"))
            for a, legal in enumerate(spot["mask"]):
                lo, p, hi = row["min"][a], row["mean"][a], row["max"][a]
                spread = 100 * (hi - lo)
                peak = max(peak, spread)
                count = obs["counts"][a]
                check(0 <= lo <= hi <= 1 and lo - 1e-12 <= p <= hi + 1e-12
                      and spread == row["spreadPP"][a] <= 0.0001 and (legal or hi == count == 0)
                      and count == counts[name, hand, a]
                      and obs["rates"][a] == (count / n if n else None), (file, name, hand, a))
        for a in range(8):
            mean = math.fsum(row["combinations"] * row["mean"][a] for row in rows) / 1326
            count = sum(row["observed"]["counts"][a] for row in rows)
            check(abs(mean - spot["mean"][a]) <= 1e-9 and count == spot["observed"]["counts"][a], (file, name, a))
    return peak


def selection(root, run, models):
    original = (root / run["reference"]["source"]).resolve()
    old = read(original / "run.json")
    old_seeds, _ = deals(original, old)
    check(old_seeds == run["reference"]["reservedSeeds"], original)
    candidate = read(root / "candidate.json")
    ref = candidate["reference"]
    check(ref == run["reference"]["identity"] and ref["runSha256"] == sha(original / "run.json")
          and ref["modelSha256"] == sha(original / f"generations/G{ref['generation']}/model.onnx")
          and ref["experimentId"] == old["experimentId"] != run["experimentId"], original)
    for name, digest in candidate["artifacts"].items():
        check(sha(root / name) == digest, name)
    settings = run["plan"]["evaluation"]
    board = read(root / "selection.json")
    scores = {}
    peak = 0.0
    for k, score in zip(range(0, 101, 10), board["scores"], strict=True):
        folder = root / f"selection/G{k}"
        report = read(folder / "report.json")
        graph = models[k]["files"]["model.onnx"]
        net = 0
        with (folder / "pairs.csv").open(encoding="utf-8", newline="") as stream:
            for entry, (bot, unit, leg) in zip(csv.DictReader(stream), product(BOTS, range(1000), range(2)), strict=True):
                x = int(entry["netA"])
                check((entry["opponentId"], int(entry["unit"]), int(entry["leg"])) == (bot, unit, leg)
                      and entry["modelSha256"] == graph and entry["seed"] == settings["selectionSeed"]
                      and entry["bigBlind"] == "100" and x == -int(entry["netB"]), folder)
                net += x
        for row in (score, report):
            check(row["netA"] == net and row["generation"] == k and row["modelSha256"] == graph
                  and row["hands"] == 10000 and abs(row["bbPer100"] - net / 10000) <= 1e-8, folder)
        scores[k] = net
        peak = max(peak, ranges(root / f"diagnostics/G{k}/ranges.json", graph, folder))
    best = min(range(10, 101, 10), key=lambda k: (-scores[k], k))
    check(best == board["candidate"]["generation"] == candidate["generation"]
          and candidate["modelSha256"] == models[best]["files"]["model.onnx"]
          and candidate["tensorSha256"] == models[best]["tensorSha256"]
          and candidate["experimentId"] == run["experimentId"] and candidate["status"] == "AWAITING_P1_8"
          and candidate["runSha256"] == sha(root / "run.json")
          and candidate["selectionSha256"] == sha(root / "selection.json")
          and candidate["selectionBB100"] == scores[best] / 10000
          and all(candidate[key] == settings[key] for key in ("finalSeed", "comparisonSeed"))
          and list(root.rglob("candidate.json")) == [root / "candidate.json"], "candidate.json")
    return old_seeds, {"winner": best, "netChipsByGeneration": scores, "maxSpreadPP": peak,
                       "candidateSha256": sha(root / "candidate.json"), "modelSha256": candidate["modelSha256"]}


def verify(root, short):
    run = read(root / "run.json")
    example = "range169-smoke.json" if short else "range169-train.json"
    check(run["config"] == read(Path(__file__).resolve().parents[2] / "examples/p1" / example), root / "run.json")
    log = [json.loads(row) for row in (root / "metrics.ndjson").read_bytes().splitlines()]
    steps = count = 0
    previous = None
    run_sha = sha(root / "run.json")
    models = []
    shuffle = torch.Generator(device="cpu").manual_seed(int(run["plan"]["streams"]["shuffle"]))
    for k in range(len(log) + 1):
        folder = root / f"generations/G{k}"
        if k:
            row = log[k - 1]
            count += row["decisions"]
            steps += 4 * math.ceil(row["decisions"] / 256)
            order = hashlib.sha256()
            for _ in range(4):
                order.update(torch.randperm(row["decisions"], generator=shuffle).numpy().tobytes())
            check(order.hexdigest() == row["sampleOrderSha256"], (folder, "sample order"))
            check(row["totalAdamSteps"] == steps and row["iteration"] == k - 1, (folder, "steps"))
        meta = checkpoint(folder, k, previous, run_sha, steps, shuffle)
        check(meta["metrics"] == (log[k - 1] if k else None), folder)
        models.append(meta)
        previous = sha(folder / "checkpoint.json")
    pointer = read(root / "current.json")
    check(pointer["checkpointSha256"] == previous and pointer["generation"] == len(log)
          and len(log) == (2 if short else 100), root / "current.json")
    used, groups = deals(root, run)
    expected = {"self": 40, "bots": 30, "previous": 10} if short else {"self": 200000, "bots": 101000, "previous": 99000}
    check(groups == expected and len(pointer["consumedSeries"]) == (13 if short else 1085), root / "series")
    result = {"experimentId": run["experimentId"], "generations": len(models), "trainingHands": groups,
              "series": len(pointer["consumedSeries"]), "decisions": count, "adamSteps": steps,
              "runSha256": run_sha, "finalTensors": models[-1]["tensorSha256"]}
    if short:
        check(len(used) == 13 and not run["selection"] and not any((root / name).exists() for name in
              ("selection.json", "selection", "candidate.json", "diagnostics")), root)
    else:
        old_seeds, scores = selection(root, run, models)
        check(len(used) == 1088 and set(old_seeds).isdisjoint(used), "deal overlap")
        audit = read(root / "diagnostics/checks.json")
        training, controls = audit["training"], audit["selection"]
        check(not audit["errors"] and training["handsByOpponent"] == expected
              and training["adamSteps"] == steps and training["decisions"] == count
              and training["inputHashesRechecked"] == 100
              and controls["series"] == 55 and controls["hands"] == 110000
              and controls["finalHands"] == controls["trainableDecisions"] == 0
              and sum(g["positions"] for g in audit["generations"]) == 58344, "diagnostics/checks.json")
        result.update(scores)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--smoke", required=True, type=Path)
    parser.add_argument("--run", type=Path)
    args = parser.parse_args()
    torch.set_num_threads(1)
    result = {"smoke": verify(args.smoke, True)}
    if args.run is not None:
        result["main"] = verify(args.run, False)
    print(json.dumps(result, indent=2))
