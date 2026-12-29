"""Reconcile decisions seen in paired selection with exact synthetic range probes."""

from collections import Counter
import csv
from itertools import combinations, permutations
import math

import torch

from . import experience, plan, policy
from .runtime import java

# Expected pot-grid-v1 actions in index order for the four 100 BB fixtures.
SCENARIOS = {
    "BTN_FIRST": ["FOLD", "-", "CALL", "RAISE:200", "-", "-", "RAISE:300", "RAISE:10000"],
    "BB_VS_LIMP": ["-", "CHECK", "-", "RAISE:200", "-", "-", "RAISE:300", "RAISE:10000"],
    "BB_VS_2BB": ["FOLD", "-", "CALL", "RAISE:300", "RAISE:333", "RAISE:400", "RAISE:600", "RAISE:10000"],
    "BB_VS_3BB": ["FOLD", "-", "CALL", "RAISE:500", "-", "RAISE:600", "RAISE:900", "RAISE:10000"],
}
RANKS = plan.ENCODING["classRanks"]
PAIRS = list(combinations(range(52), 2))


def class_index(first, second):
    """Scalar oracle independent of the graph's matrix products."""
    high, low = sorted((12 - first // 4, 12 - second // 4))
    return 13 * high + low if first % 4 == second % 4 else 13 * low + high


def label(index):
    i, j = divmod(index, 13)
    suffix = "" if i == j else "s" if i < j else "o"
    return RANKS[min(i, j)] + RANKS[max(i, j)] + suffix


def _frequencies(counts):
    total = sum(counts)
    return {"decisions": total, "counts": counts,
            "rates": [n / total if total else None for n in counts]}


class Observations:
    """One running hand at a time. Never use hidden cards or retain raw decisions."""

    def __init__(self, button, bb):
        self.button = button
        self.bb = bb
        self.totals = {"BTN/SB": Counter(), "BB": Counter()}
        self.by_bot = {role: Counter() for role in self.totals}
        self.counts = {name: [[0] * 8 for _ in range(169)] for name in SCENARIOS}
        self.preflop = set()

    def decision(self, row):
        view = row["observation"]
        if row["player"] != "A" or view["street"] != "PREFLOP":
            return
        self.preflop.add(row["action"]["type"])
        if row["decisionIndex"] == 0:
            name = "BTN_FIRST"
        elif row["decisionIndex"] == 1:
            opening = view["streetBets"][self.button]
            name = {self.bb: "BB_VS_LIMP", 2 * self.bb: "BB_VS_2BB", 3 * self.bb: "BB_VS_3BB"}.get(opening)
            if not name:
                return
        else:
            return
        hand = class_index(*(experience.CARDS[c] for c in view["holeCards"]))
        self.counts[name][hand][row["model"]["index"]] += 1

    def end(self, row, opponent):
        role = "BTN/SB" if row["seatA"] == self.button else "BB"
        totals = self.totals[role]
        self.by_bot[role][opponent] += row["netA"]
        totals["hands"] += 1
        totals["netA"] += row["netA"]
        totals["preflopHands"] += bool(self.preflop)
        totals["vpipHands"] += bool(self.preflop.intersection(("CALL", "RAISE")))
        totals["pfrHands"] += "RAISE" in self.preflop
        self.preflop.clear()

    def summary(self):
        rows = {}
        for role, counts in self.totals.items():
            n = counts["preflopHands"]
            per_bot = counts["hands"] // len(plan.BOTS)
            if sum(self.by_bot[role].values()) != counts["netA"] or not per_bot:
                raise ValueError(f"{role}: incomplete positional scores")
            rows[role] = {**counts, "bbPer100": 100 * counts["netA"] / (self.bb * counts["hands"]),
                          "bbPer100ByBot": {name: 100 * self.by_bot[role][name] / (self.bb * per_bot)
                                            for name in plan.BOTS},
                          "vpip": counts["vpipHands"] / n if n else None,
                          "pfr": counts["pfrHands"] / n if n else None}
        return rows


def observed(root, run, k, sha, run_ids):
    """Recheck every CSV hand against the sealed, fully parsed PB1 blocks."""
    table = run["plan"]["table"]
    result = Observations(table["buttonSeat"], table["bigBlind"])
    csvfile = root / "selection" / f"G{k}" / "pairs.csv"
    name = plan.generation(k)
    with csvfile.open(encoding="utf-8", newline="") as stream:
        rows = csv.DictReader(stream)
        for entry in run["selection"][str(k)]:
            config = plan.read_json(root / entry["config"])
            expected = {"experimentId": run["experimentId"], "seriesId": entry["seriesId"],
                        "iteration": str(k), "purpose": "selection"}

            def check_end(end):
                row = next(rows, None)
                if (not row or row["opponentId"] != config["agentB"] or row["seed"] != config["seed"]
                        or row["modelSha256"] != sha or any(int(row[key]) != end[key] for key in
                                                          ("unit", "leg", "bigBlind", "netA", "netB"))):
                    raise ValueError(f"{csvfile}: payout mismatch at {entry['seriesId']}/{end['unit']}/{end['leg']}")
                result.end(end, config["agentB"])

            model = {"agentId": name, "modelSha256": sha, "modelVersion": name}
            samples, _ = experience.read_series(
                root / entry["directory"], config, {name: model},
                run_ids, expected, [], check_end, on_decision=result.decision)
            if samples:
                raise ValueError(f"{csvfile}: selection entered the training set")
        if next(rows, None) is not None:
            raise ValueError(f"{csvfile}: surplus hands")
    return result


def _positions(context):
    x = torch.zeros(len(PAIRS), 128)
    x[:, 104:] = torch.tensor(context, dtype=torch.float32)
    x.scatter_(1, torch.tensor(PAIRS), 1)
    return x


@torch.no_grad()
def verify_encoding(encoder):
    """Check all classes, permutations, and positions independently of learned weights."""
    starts = _positions(policy.positions()[0, 104:].tolist())
    expected = torch.tensor([class_index(*pair) for pair in PAIRS])
    counts = torch.bincount(expected, minlength=169)
    types = {str(n): int((counts == n).sum()) for n in (6, 4, 12)}
    if types != {"6": 13, "4": 78, "12": 78} or any(class_index(b, a) != class_index(a, b) for a, b in PAIRS):
        raise ValueError("Invalid hand class partition")
    base = torch.cat((starts, policy.positions()))
    z = encoder(base)
    if not torch.equal(z[:len(starts), :169], torch.nn.functional.one_hot(expected, 169).float()):
        raise ValueError("Class encoding disagrees with enumeration")
    if len(z[:len(starts)].unique(dim=0)) != 169 or not torch.equal(z[:, 273:], base[:, 104:]):
        raise ValueError("Unexpected internal range representation")
    for order in permutations(range(4)):
        x = base.clone()
        x[:, :104] = base[:, :104].reshape(-1, 26, 4)[:, :, order].flatten(1)
        if not torch.equal(encoder(x), z):
            raise ValueError(f"Suit invariance failed: {order}")
    return {"classes": 169, "classesByCombinationCount": types, "startingHands": len(starts),
            "reversedHands": len(starts), "preflopPermutations": 24 * len(starts),
            "fixturePermutations": 24 * (len(base) - len(starts)), "mismatches": 0}


@torch.no_grad()
def _sensitivity(network, x, mask, original):
    # This local tensor is never returned to the trainer, or used by the selector.
    z = network.encode(x)
    z[:, :169] = 0
    logits = network.policy(network.body(z)).double()
    changed = logits.masked_fill(~mask, -torch.inf).softmax(1)
    distances = 0.5 * (original - changed).abs().sum(1)
    if not torch.isfinite(distances).all():
        raise ValueError("Non-finite class sensitivity")
    return {"mean": distances.mean().item(), "max": distances.max().item()}


def _summarize(probs, counts):
    groups = [[] for _ in range(169)]
    for i, pair in enumerate(PAIRS):
        groups[class_index(*pair)].append(i)
    classes = []
    for index, ids in enumerate(groups):
        block = probs[ids]
        smallest, largest = block.amin(0), block.amax(0)
        classes.append({"index": index, "hand": label(index), "combinations": len(ids), "mean": block.mean(0).tolist(),
                        "min": smallest.tolist(), "max": largest.tolist(),
                        "spreadPP": ((largest - smallest) * 100).tolist(),
                        "observed": _frequencies(counts[index])})
    mean = probs.mean(0).tolist()
    weighted = [math.fsum(c["combinations"] * c["mean"][i] for c in classes) / len(PAIRS) for i in range(8)]
    error = max(abs(a - b) for a, b in zip(mean, weighted, strict=True))
    spread = max(max(row["spreadPP"]) for row in classes)
    if error > 1e-9 or spread > 0.0001:
        raise ValueError(f"Range class aggregation failed: mean error {error}, spread {spread} pp")
    totals = [sum(column) for column in zip(*counts, strict=True)]
    return {"classes": classes, "mean": mean, "meanError": error, "maxSpreadPP": spread,
            "observed": _frequencies(totals)}


@torch.no_grad()
def measure(folder, k, sha, network, observations):
    """The Java engine prepares the legal actions. PyTorch independently checks every probability."""
    data = plan.decode_json(java("ranges", str(folder / "model.onnx"), plan.generation(k), sha))
    if data["suitChecks"] != 192 or [s["name"] for s in data["spots"]] != list(SCENARIOS):
        raise ValueError("Incomplete Java range checks")
    spots = {}
    for spot in data["spots"]:
        name = spot["name"]
        x = _positions(spot["context"])
        legal = torch.tensor(spot["mask"], dtype=torch.bool)
        if spot["actions"] != SCENARIOS[name] or legal.tolist() != [action != "-" for action in spot["actions"]]:
            raise ValueError(f"{name}: allowed actions disagree with mask")
        mask = legal.expand(len(x), 8)
        probs = torch.tensor(spot["probabilities"], dtype=torch.float64)
        if (probs.shape != mask.shape or not torch.isfinite(probs).all()
                or (probs < 0).any() or (probs[~mask] != 0).any()):
            raise ValueError(f"{name}: invalid probability")
        norm_error = (probs.sum(1) - 1).abs().max().item()
        reference = policy.masked_policy(network, x, mask)[0].exp()
        if norm_error > 1e-6 or not torch.allclose(probs, reference, rtol=1e-5, atol=1e-5):
            raise ValueError(f"{name}: ONNX and PyTorch range mismatch")
        result = _summarize(probs, observations.counts[name])
        if any(n and not enabled for n, enabled in zip(result["observed"]["counts"], spot["mask"], strict=True)):
            raise ValueError(f"{name}: observed an unavailable action")
        spots[name] = {**result, "actions": spot["actions"], "mask": spot["mask"],
                       "normalizationError": norm_error, "maxParityError": (probs - reference).abs().max().item(),
                       "classSensitivity": _sensitivity(network, x, mask, reference)}
        if not torch.equal(reference, policy.masked_policy(network, x, mask)[0].exp()):
            raise ValueError("Range diagnostics changed normal model answers")
    return {"schemaVersion": 1, "method": "ranges-v1", "generation": k, "modelSha256": sha,
            "policyProfile": network.profile, "rankOrder": RANKS, "suitChecks": data["suitChecks"],
            "positions": observations.summary(), "scenarios": spots}
