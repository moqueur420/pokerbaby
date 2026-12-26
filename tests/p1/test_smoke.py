"""P1.1–P1.3 cross-runtime acceptance. Requires the installed Java runner and pinned CPU packages."""

import csv
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import torch

from pokerbaby_train.experience import read_series
from pokerbaby_train.experiment import execute
from pokerbaby_train.plan import read_json
from pokerbaby_train.policy import make_network, positions, tensor_sha
from pokerbaby_train.runtime import ROOT
from pokerbaby_train.update import advantages, update

EXAMPLES = ROOT / "examples/p1"


def reference_tensor(view):
    """Independent test oracle on actual visible observations. No game transitions."""
    values = [0.0] * 128
    for key, offset in [("holeCards", 0), ("board", 52)]:
        for rank, suit in view[key]:
            values[offset + 4 * "23456789TJQKA".index(rank) + "cdhs".index(suit)] = 1
    values[104 + ("PREFLOP", "FLOP", "TURN", "RIVER").index(view["street"])] = 1
    me = view["seat"]
    values[108] = int(view["buttonSeat"] == me)
    values[109] = view["smallBlind"] / view["bigBlind"]
    legal = view["legalActions"]
    bounds = legal.get("bet", legal.get("raise", [0, 0]))
    amounts = [view[key][seat] for key in ["startingStacks", "stacks", "streetBets", "contributions"]
               for seat in (me, 1 - me)]
    amounts.extend([view["pot"], view["lastRaiseIncrement"], legal["callAmount"], *bounds])
    values[110:123] = [n / (n + view["bigBlind"]) for n in amounts]
    values[123:125] = [int("bet" in legal), int("raise" in legal)]
    counts = [0, 0, 0]
    for event in view["history"]:
        if event["type"] == "deal_board":
            counts = [0, 0, 0]
        if event["type"] == "action" and event["seat"] != me:
            counts[{"CHECK": 0, "CALL": 1, "BET": 2, "RAISE": 2}[event["action"]["type"]]] += 1
    values[125:] = [min(n, 8) / 8 for n in counts]
    return torch.tensor(values, dtype=torch.float32)


class TensorTest(unittest.TestCase):
    def test_shared_preflop_reference(self):
        with (EXAMPLES / "positions.tsv").open(encoding="utf-8") as source:
            first = next(csv.DictReader(source, delimiter="\t"))
        x = positions()
        self.assertEqual((8, 128), x.shape)
        self.assertEqual(torch.float32, x.dtype)
        self.assertEqual(first["mask"], "10110011")
        expected = [0.0] * 128
        for bit in (45, 51, 104, 108, 124):
            expected[bit] = 1
        expected[109] = 0.5
        amounts = [10000, 10000, 9950, 9900, 50, 100, 50, 100, 150, 100, 50, 200, 10000]
        expected[110:123] = [n / (n + 100) for n in amounts]
        self.assertTrue(torch.equal(x[0], torch.tensor(expected, dtype=torch.float32)))

    def test_initialization_and_shuffling_do_not_share_state(self):
        state = torch.random.get_rng_state().clone()
        shuffle = torch.Generator().manual_seed(7)
        expected = torch.randperm(100, generator=torch.Generator().manual_seed(7))
        initial = tensor_sha(make_network(42, "cpu"))
        self.assertNotEqual(initial, tensor_sha(make_network(43, "cpu")))
        self.assertTrue(torch.equal(expected, torch.randperm(100, generator=shuffle)))
        self.assertTrue(torch.equal(state, torch.random.get_rng_state()))
        self.assertEqual(initial, tensor_sha(make_network(42, "cpu")))

    def test_hand_boundaries_in_the_smoke_update(self):
        rows = [{"value": 0.25}, {"value": 0.5}]
        result = list(advantages(rows, 1.0, {"gamma": 1.0, "lambda": 0.95}))
        self.assertEqual([a for _, a, _ in result], [0.725, 0.5])
        self.assertEqual([r for _, _, r in result], [0.975, 1.0])


class SmokeTest(unittest.TestCase):
    def test_cpu_smoke_recovery_and_frozen_samples(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp)
            baseline = path / "baseline"
            repeated = path / "repeated"
            config = EXAMPLES / "smoke.json"
            first = execute("train", baseline, config)
            self.assertEqual((2, 80, 13), (first["generation"], first["hands"], first["series"]))
            self.check_tensors(baseline)
            calls = 0

            def interrupt(*args):
                nonlocal calls
                result = update(*args)
                calls += 1
                if calls == 2:
                    raise RuntimeError("interrupted before publishing G2")
                return result

            with patch("pokerbaby_train.update.update", side_effect=interrupt):
                with self.assertRaisesRegex(RuntimeError, "interrupted"):
                    execute("train", repeated, config)
            self.assertFalse((repeated / "generations/G2").exists())
            second = execute("resume", repeated)
            self.assertNotEqual(first["experimentId"], second["experimentId"])
            self.assertEqual(first["tensorSha256"], second["tensorSha256"])
            self.assertEqual(second, execute("resume", repeated))
            self.check_reproducibility(baseline, repeated)
            self.check_corruption(repeated)

    def check_tensors(self, path):
        samples = 0
        seats = set()
        for file in (path / "series").glob("*/blocks/*/experience.ndjson"):
            for line in file.read_text(encoding="utf-8").splitlines():
                row = json.loads(line)
                if "model" not in row:
                    continue
                actual = torch.tensor(row["model"]["x"], dtype=torch.float32)
                self.assertTrue(torch.equal(actual, reference_tensor(row["observation"])))
                samples += 1
                seats.add(row["seat"])
        self.assertGreater(samples, 0)
        self.assertEqual({0, 1}, seats)

    def check_reproducibility(self, first, second):
        a, b = [read_json(p / "run.json") for p in (first, second)]
        self.assertEqual(a["plan"], b["plan"])
        self.assertEqual(a["series"], b["series"])
        self.assertEqual(a["environment"], b["environment"])
        self.assertEqual(a["environment"]["device"], "cpu")
        self.assertEqual(a["environment"]["schemas"]["actionVersion"], "pot-grid-v1")
        for group in a["series"]:
            for item in group:
                for name in (item["config"], item["directory"] + "/results.sha256"):
                    self.assertEqual((first / name).read_bytes(), (second / name).read_bytes())
        self.assertEqual((first / "metrics.ndjson").read_bytes(), (second / "metrics.ndjson").read_bytes())
        hashes = set()
        for k in range(3):
            relative = f"generations/G{k}/checkpoint.json"
            ref, other = (read_json(p / relative) for p in (first, second))
            self.assertEqual(ref["tensorSha256"], other["tensorSha256"])
            self.assertEqual(ref["metrics"], other["metrics"])
            hashes.add(ref["tensorSha256"])
        self.assertEqual(3, len(hashes))

    def check_corruption(self, path):
        job = read_json(path / "iteration-0000.json")
        entry = job["series"][0]
        models = {m["agentId"]: m for m in job["models"]}
        config = read_json(path / entry["config"])
        directory = path / entry["directory"]
        with (directory / "blocks/0/experience.ndjson").open("ab") as out:
            out.write(b"!")
        with self.assertRaisesRegex(ValueError, "integrity"):
            read_series(directory, config, models, set())
        with (path / "generations/G0/model.onnx").open("ab") as out:
            out.write(b"!")
        with self.assertRaisesRegex(ValueError, "checksum"):
            execute("resume", path)
