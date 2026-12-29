"""End-to-end CPU acceptance. Requires the installed Java runner and pinned CPU packages."""

import csv
from itertools import groupby
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import torch

from pokerbaby_train.experience import read_series
from pokerbaby_train.experiment import execute
from pokerbaby_train.series import collect
from pokerbaby_train.plan import read_json
from pokerbaby_train.policy import make_network, positions, tensor_sha
from pokerbaby_train.runtime import ROOT, file_sha, java
from pokerbaby_train.update import update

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


class SmokeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # Share the read-only run. Failure injection below always uses separate files.
        storage = tempfile.TemporaryDirectory()
        cls.addClassCleanup(storage.cleanup)
        cls.root = Path(storage.name)
        cls.baseline = cls.root / "baseline"
        cls.first = execute("train", cls.baseline, EXAMPLES / "smoke.json")

    def test_cpu_smoke_recovery_and_frozen_samples(self):
        with tempfile.TemporaryDirectory() as temp:
            repeated = Path(temp) / "repeated"
            config = EXAMPLES / "smoke.json"
            self.assertEqual((2, 80, 13), (self.first["generation"], self.first["hands"], self.first["series"]))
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
            self.check_rejected_update(repeated)
            second = execute("resume", repeated)
            self.assertNotEqual(self.first["experimentId"], second["experimentId"])
            self.assertEqual(self.first["tensorSha256"], second["tensorSha256"])
            self.assertEqual(second, execute("resume", repeated))
            self.check_reproducibility(self.baseline, repeated)
            self.check_corruption(repeated)

    def test_accepted_series_cover_the_scheduled_opponents_once(self):
        root = self.baseline
        run = read_json(root / "run.json")
        pointer = read_json(root / "current.json")
        self.assertEqual(pointer["experimentId"], run["experimentId"])
        self.assertEqual(pointer["checkpointSha256"], file_sha(root / "generations/G2/checkpoint.json"))
        self.assertEqual((2, 2), (pointer["nextIteration"], pointer["generation"]))
        consumed = []
        for k, units in enumerate(([10, 2, 2, 2, 2, 2], [10, 1, 1, 1, 1, 1, 5])):
            task = read_json(root / f"iteration-{k:04d}.json")
            point = read_json(root / f"generations/G{k + 1}/checkpoint.json")
            self.assertEqual(units, [s["units"] for s in task["series"]])
            self.assertEqual([f"G{k}", *run["plan"]["opponents"]["bots"], *(["G0"] if k else [])],
                             [s["agentB"] for s in task["series"]])
            metrics = point["metrics"]
            self.assertEqual(40, metrics["hands"])
            self.assertEqual(metrics["decisions"], sum(s["trainableDecisions"] for s in metrics["series"].values()))
            self.assertEqual(metrics["rewardBB"], sum(s["netA"] for s in metrics["series"].values()) / 100)
            for entry in task["series"]:
                self.assertEqual(f"G{k}", entry["agentA"])
                self.assertEqual(["A", "B"] if entry["agentB"] == f"G{k}" else ["A"], entry["trainable"])
                manifest = read_json(root / entry["directory"] / "manifest.json")
                self.assertEqual("none", manifest["config"]["history"])
                self.assertEqual({"experimentId": run["experimentId"], "seriesId": entry["seriesId"],
                                  "iteration": str(k), "purpose": "training"},
                                 manifest["experience"]["parameters"])
                self.assertEqual(metrics["series"][entry["seriesId"]]["hands"], 2 * entry["units"])
                consumed.append({"seriesId": entry["seriesId"], "runId": manifest["runId"]})
        self.assertEqual(consumed, pointer["consumedSeries"])

    def test_initial_generation_preserves_outputs_after_reload_and_export(self):
        # Compare the pre-training model to the archived G0 after both updates.
        # The Java runner also checks these probes with N=1 before collecting hands.
        from onnx.reference import ReferenceEvaluator

        generation = self.baseline / "generations/G0"
        seed = read_json(self.baseline / "run.json")["plan"]["streams"]["init"]
        initial = make_network(seed, "cpu").eval()
        state = torch.load(generation / "state.pt", weights_only=True, map_location="cpu")
        restored = make_network(0, "cpu").eval()
        restored.load_state_dict(state["network"])
        self.assertEqual(tensor_sha(initial), tensor_sha(restored))
        self.assertEqual(tensor_sha(restored), read_json(generation / "checkpoint.json")["tensorSha256"])
        probes = read_json(generation / "probes.json")
        self.assertEqual(32, len(probes))
        x = torch.tensor([row["x"] for row in probes], dtype=torch.float32)
        self.assertTrue(torch.equal(positions(), x[:8]))
        self.assertEqual(32, len(set(tuple(row["x"]) for row in probes)))
        with torch.no_grad():
            logits, values = restored(x)
        self.assertEqual(logits.tolist(), [row["logits"] for row in probes])
        self.assertEqual(values[:, 0].tolist(), [row["value"] for row in probes])
        graph = ReferenceEvaluator(str(generation / "model.onnx"))
        for rows in ([0], list(range(32)), list(reversed(range(32)))):
            scores, bb = graph.run(["logits", "value"], {"x": x[rows].numpy()})
            torch.testing.assert_close(torch.from_numpy(scores), logits[rows], atol=1e-5, rtol=1e-5)
            torch.testing.assert_close(torch.from_numpy(bb), values[rows], atol=1e-5, rtol=1e-5)

    def test_java_rejects_extra_onnx_rows_before_playing(self):
        import onnx

        # A graph with valid dynamic metadata and correct first row, but twice as many outputs.
        folder = self.root / "bad-shape"
        folder.mkdir()
        source = self.baseline / "generations/G0"
        graph = onnx.load(source / "model.onnx")
        for node in graph.graph.node:
            for i, name in enumerate(node.input):
                if name == "x":
                    node.input[i] = "doubled"
        graph.graph.node.insert(0, onnx.helper.make_node("Concat", ["x", "x"], ["doubled"], axis=0))
        onnx.checker.check_model(graph)
        onnx.save(graph, folder / "model.onnx")
        (folder / "probes.json").write_bytes((source / "probes.json").read_bytes())
        job = read_json(self.baseline / "iteration-0000.json")
        job["models"][0].update(file="model.onnx", modelSha256=file_sha(folder / "model.onnx"))
        job["series"] = []
        (folder / "job.json").write_text(json.dumps(job), encoding="utf-8")
        with self.assertRaisesRegex(RuntimeError, r"Expected logits\[1,8\] and value\[1,1\]"):
            java("run", str(folder / "job.json"))

    def check_rejected_update(self, path):
        def corrupt_sample(*args):
            samples, summary = read_series(*args)
            if samples:
                steps, _ = samples[0]
                steps[0]["value"] += 1
            return samples, summary

        folder = path / "generations"
        before = {p: file_sha(p) for p in (folder / "G1").iterdir()}
        with patch("pokerbaby_train.experience.read_series", side_effect=corrupt_sample):
            with self.assertRaisesRegex(ValueError, "frozen policy"):
                execute("resume", path)
        self.assertFalse((folder / "G2").exists())
        self.assertEqual(before, {p: file_sha(p) for p in (folder / "G1").iterdir()})

    def test_tensors_match_visible_observations(self):
        samples = 0
        seats = set()
        for file in (self.baseline / "series").glob("*/blocks/*/experience.ndjson"):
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

    def test_trajectories_separate_hands_players_and_generations(self):
        # Reconstruct the expected groups directly from the simulator's stream:
        # both players in self-play, only the current generation against an older one.
        path = self.baseline
        for iteration in range(2):
            job = read_json(path / f"iteration-{iteration:04d}.json")
            models = {m["agentId"]: m for m in job["models"]}
            run_ids = set()
            for entry in job["series"]:
                folder = path / entry["directory"]
                actual, _ = read_series(folder, read_json(path / entry["config"]), models, run_ids)
                run_id = read_json(folder / "manifest.json")["runId"]
                expected = []
                blocks = sorted((folder / "blocks").iterdir(), key=lambda p: int(p.name))
                for block in blocks:
                    lines = (block / "experience.ndjson").read_text(encoding="utf-8").splitlines()
                    for _, hand in groupby(map(json.loads, lines), key=lambda r: (r["unit"], r["leg"], r["handIndex"])):
                        *moves, end = hand
                        for player in ("A", "B"):
                            steps = [{**m["model"], "key": (run_id, m["unit"], m["leg"], m["handIndex"],
                                                           m["decisionIndex"], player)}
                                     for m in moves if m["player"] == player
                                     and m["agent"]["agentId"] == f"G{iteration}"]
                            if steps:
                                seat = end["seat" + player]
                                chips = end["finalStacks"][seat] - end["initialStacks"][seat]
                                expected.append((steps, chips / end["bigBlind"]))
                self.assertEqual(actual, expected, entry["seriesId"])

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
        logs = [[json.loads(line) for line in (p / "metrics.ndjson").read_bytes().splitlines()]
                for p in (first, second)]
        for log in logs:
            self.assertEqual([0, 1], [m["iteration"] for m in log])
            for metrics in log:
                counters = metrics.pop("performance")
                for key in ("collectionSeconds", "trainingSeconds", "peakMemoryBytes", "handsPerSecond"):
                    self.assertGreater(counters[key], 0)
                self.assertAlmostEqual(metrics["hands"] / counters["collectionSeconds"], counters["handsPerSecond"])
        self.assertEqual(*logs)
        hashes = set()
        for k in range(3):
            relative = f"generations/G{k}/checkpoint.json"
            ref, other = (read_json(p / relative) for p in (first, second))
            self.assertEqual(ref["tensorSha256"], other["tensorSha256"])
            if k:
                for checkpoint in (ref, other):
                    checkpoint["metrics"].pop("performance")
                    self.assertEqual(logs[0][k - 1], checkpoint["metrics"])
            states = [torch.load(p / f"generations/G{k}/state.pt", weights_only=True, map_location="cpu")
                      for p in (first, second)]
            torch.testing.assert_close(*states, atol=0, rtol=0)
            hashes.add(ref["tensorSha256"])
        self.assertEqual(3, len(hashes))

    def check_corruption(self, path):
        job = read_json(path / "iteration-0000.json")
        entry = job["series"][0]
        models = {m["agentId"]: m for m in job["models"]}
        config = read_json(path / entry["config"])
        directory = path / entry["directory"]
        wrong = {**models["G0"], "modelVersion": "G1"}
        with self.assertRaisesRegex(ValueError, "generation"):
            read_series(directory, config, {"G0": wrong}, set())
        with patch("pokerbaby_train.series.java") as launch:
            with self.assertRaisesRegex(ValueError, "wrong training generation"):
                collect(path, {**job, "iteration": 1}, False, read_json(path / "run.json")["plan"], set())
            launch.assert_not_called()
        with (directory / "blocks/0/experience.ndjson").open("ab") as out:
            out.write(b"!")
        with self.assertRaisesRegex(ValueError, "integrity"):
            read_series(directory, config, models, set())
        with (path / "generations/G0/model.onnx").open("ab") as out:
            out.write(b"!")
        with self.assertRaisesRegex(ValueError, "checksum"):
            execute("resume", path)
