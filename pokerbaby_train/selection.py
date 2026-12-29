"""Interim paired games scheduled by pool-v1. No optimizer or final evaluation here."""

import csv

from . import series
from .checkpoints import atomic_file, write_json
from .plan import read_json
from .runtime import file_sha


def evaluate(path, run, k, pool, run_ids, resume, *, committed=False):
    """Report each generation on the same deals and keep all control hands outside PPO."""
    task = series.job(run, k, pool, selection=True)
    model = task["models"][0]["modelSha256"]
    folder = path / "selection" / f"G{k}"
    folder.mkdir(parents=True, exist_ok=True)
    report = folder / "report.json"
    pairs = folder / "pairs.csv"
    verified = committed or report.exists()
    if verified:
        _, summaries, receipt, _ = series.collect(path, task, resume, run["plan"], run_ids, verify=True)
    else:
        with atomic_file(pairs) as out:
            writer = csv.writer(out, lineterminator="\n")
            writer.writerow(["modelSha256", "opponentId", "seed", "unit", "leg", "bigBlind", "netA", "netB"])

            def record(entry, end):
                writer.writerow([model, entry["agentB"], entry["seed"], end["unit"], end["leg"],
                                 end["bigBlind"], end["netA"], end["netB"]])

            samples, summaries, receipt, _ = series.collect(path, task, resume, run["plan"], run_ids, on_end=record)
            if samples:
                raise ValueError(f"G{k}: selection data assigned to training")
    evaluation = run["plan"]["evaluation"]
    hands = 2 * evaluation["selectionPairsPerBot"]
    if any(row["hands"] != hands for row in summaries.values()):
        raise ValueError(f"G{k}: incomplete selection")
    net = sum(row["netA"] for row in summaries.values())
    blind = run["plan"]["table"]["bigBlind"]
    # Every opponent has the same number of hands and blind, so total chips
    # compare the exact, equally weighted means without floating point ties.
    result = {"generation": k, "modelSha256": model, "seed": evaluation["selectionSeed"],
              "hands": len(summaries) * hands, "netA": net, "bbPer100": 100 * net / (blind * hands * len(summaries)),
              "series": summaries, "pairsSha256": file_sha(pairs), "receiptSha256": file_sha(receipt)}
    if verified:
        if result != read_json(report):
            raise ValueError(f"{report}: selection checksum or result mismatch")
    else:
        write_json(report, result)
        print(f"Selection G{k}: {result['hands']} hands, {result['bbPer100']:.3f} BB/100", flush=True)
    return {key: result[key] for key in ("generation", "modelSha256", "netA", "hands", "bbPer100")}


def best(scores):
    trained = [row for row in scores if row["generation"] > 0]
    return max(trained, key=lambda row: (row["netA"], -row["generation"]), default=None)
