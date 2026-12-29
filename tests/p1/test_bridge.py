"""СВ-01–04. PB1 reference bytes, the real ONNX evaluator and damaged prefixes."""

from collections import Counter
import json
from pathlib import Path
import shutil
import tempfile
import unittest

import torch

from pokerbaby_train.experience import read_series
from pokerbaby_train.plan import expand, read_json
from pokerbaby_train.policy import export, make_network
from pokerbaby_train.runtime import ROOT, file_sha, java, run_java
from pokerbaby_train.series import layout


def write(path, obj):
    path.write_text(json.dumps(obj), encoding="utf-8")


class BridgeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        storage = tempfile.TemporaryDirectory()
        cls.addClassCleanup(storage.cleanup)
        cls.root = Path(storage.name)
        torch.set_num_threads(1)
        plan = expand(read_json(ROOT / "examples/p1/smoke.json"))
        export(make_network(plan["streams"]["init"], "cpu"), cls.root)
        cls.graph = cls.root / "model.onnx"
        cls.model = {"file": "model.onnx", "modelVersion": "G0", "agentId": "G0",
                     "modelSha256": file_sha(cls.graph)}
        base = read_json(ROOT / "examples/p0/config/pairs.json")
        (cls.root / "configs").mkdir()
        settings = {"pairs": base, "forced": {**base, "stacks": [50, 50], "units": 1},
                    "model": {**base, "agentA": "G0", "agentB": "G0", "units": 2, "history": "none"}}
        entries = []
        for name, config in settings.items():
            write(cls.root / f"configs/{name}.json", config)
            entry = layout([(0, name, config)])[0][0]
            if name != "model":
                entry["trainable"] = []
            entries.append(entry)
        task = {"purpose": "training", "experimentId": "bridge", "iteration": 0, "models": [cls.model],
                "simulation": {**plan["simulation"], "threads": 1, "blockSize": 3}, "series": entries}
        write(cls.root / "job.json", task)
        java("run", str(cls.root / "job.json"))
        cls.config = settings["model"]

    def test_reference_pairs_and_zero_decision_hands(self):
        for name, count, decisions in (("pairs", 16, {"A": 52, "B": 61}), ("forced", 2, {})):
            folder = self.root / "series" / name
            config = read_json(self.root / f"configs/{name}.json")
            samples, summary = read_series(folder, config, {}, set())
            self.assertEqual([], samples)
            self.assertEqual(count, summary["hands"])
            self.assertEqual(sum(decisions.values()), summary["decisions"])
            records = [json.loads(line) for block in folder.glob("blocks/*/experience.ndjson")
                       for line in block.read_bytes().splitlines()]
            self.assertEqual(count, sum(row["type"] == "end" for row in records))
            self.assertEqual(decisions, Counter(row["player"] for row in records if row["type"] == "decision"))
            self.assertFalse(any("model" in row for row in records))
        for filename in ("hands.ndjson", "summary.json", "results.sha256"):
            self.assertEqual((ROOT / "examples/p0/expected" / filename).read_bytes(),
                             (self.root / "series/pairs" / filename).read_bytes())

    def test_local_batch_threads_and_reverse_delivery_are_byte_identical(self):
        root = self.root / "matrix"
        root.mkdir()
        for threads in (1, 4):
            write(root / f"config-{threads}.json",
                  {**self.config, "threads": threads, "history": "all", "units": 35, "blockSize": 10})
        check = run_java(str(ROOT / "tests/p1/SimulationMatrix.java"),
                         str(root), str(self.graph), self.model["modelSha256"], timeout=120)
        self.assertEqual(0, check.returncode, check.stderr)
        runs = [p for p in root.iterdir() if p.is_dir()]
        self.assertEqual(12, len(runs))
        for output in runs:
            with self.subTest(run=output.name):
                files = ["summary.json", "results.sha256", "hands.ndjson"]
                for n in range(4):
                    files.append(f"blocks/{n}/hashes.bin")
                    if output.name not in ("legacy", "disabled"):
                        files.append(f"blocks/{n}/experience.ndjson")
                for name in files:
                    self.assertEqual((root / "local-1" / name).read_bytes(), (output / name).read_bytes(), name)
        self.assertFalse(list((root / "disabled").glob("blocks/*/experience.ndjson")))
        legacy = root / "legacy"
        self.assertEqual("experience-v1", read_json(legacy / "manifest.json")["experience"]["schemaVersion"])
        old = json.loads((legacy / "blocks/0/experience.ndjson").read_bytes().splitlines()[0])
        self.assertNotIn("x", old["model"])

    def test_only_confirmed_blocks_and_unique_run_ids_are_accepted(self):
        folder = self.root / "series/model"
        tail = folder / "blocks/1"
        tail.mkdir()
        (tail / "experience.ndjson").write_bytes(b"unfinished")
        ids = set()
        samples, summary = read_series(folder, self.config, {"G0": self.model}, ids)
        self.assertEqual(4, summary["hands"])
        self.assertGreater(len(samples), 0)
        with self.assertRaisesRegex(ValueError, "runId"):
            read_series(folder, self.config, {"G0": self.model}, ids)
        with self.assertRaisesRegex(ValueError, "generation"):
            read_series(folder, self.config, {"G0": {**self.model, "modelSha256": "0" * 64}}, set())
        with self.assertRaisesRegex(ValueError, "another series"):
            read_series(folder, self.config, {"G0": self.model}, set(), {"seriesId": "changed"})

    def test_semantically_invalid_records_even_with_consistent_file_hashes(self):
        for corruption, reason in (("duplicate", "decision key"), ("missing", "hand end"),
                                   ("mask", "action or mask"), ("payout", "settlement"),
                                   ("index", "action or mask"), ("sha", "wrong agent"),
                                   ("observation", "wrong agent"), ("value", "value"),
                                   ("logProb", "prediction"), ("seat", "wrong agent")):
            with self.subTest(corruption=corruption):
                folder = self.root / ("bad-" + corruption)
                shutil.copytree(self.root / "series/model", folder)
                experience = folder / "blocks/0/experience.ndjson"
                rows = list(map(json.loads, experience.read_bytes().splitlines()))
                first = rows[0]
                model = first["model"]
                if corruption == "duplicate":
                    rows.insert(1, first)
                elif corruption == "missing":
                    rows.pop()
                elif corruption == "mask":
                    model["mask"][model["index"]] = False
                elif corruption == "payout":
                    rows[-1]["netB"] += 1
                elif corruption == "index":
                    model["index"] = 8
                elif corruption == "sha":
                    first["agent"]["modelSha256"] = "0" * 64
                elif corruption == "observation":
                    first["observation"]["seat"] ^= 1
                elif corruption == "value":
                    del model["value"]
                elif corruption == "logProb":
                    model["logProb"] = 0.1
                elif corruption == "seat":
                    first["seat"] ^= 1
                experience.write_bytes(b"".join(json.dumps(row).encode() + b"\n" for row in rows))
                block_path = folder / "blocks/0/block.json"
                block = read_json(block_path)
                block["files"]["experience.ndjson"] = {"bytes": experience.stat().st_size,
                                                       "sha256": file_sha(experience)}
                write(block_path, block)
                point = read_json(folder / "checkpoint.json")
                point["lastBlock"]["sha256"] = file_sha(block_path)
                write(folder / "checkpoint.json", point)
                with self.assertRaisesRegex(ValueError, reason):
                    read_series(folder, self.config, {"G0": self.model}, set())

    def test_completion_and_block_chain_are_required_even_when_ndjson_is_intact(self):
        source = self.root / "series/pairs"
        config = read_json(self.root / "configs/pairs.json")
        for name, file, reason in (("status", "manifest.json", "unfinished"),
                                   ("nextBlock", "checkpoint.json", "incomplete checkpoint"),
                                   ("runId", "checkpoint.json", "identity mismatch"),
                                   ("configSha256", "checkpoint.json", "identity mismatch"),
                                   ("lastBlock", "checkpoint.json", "lastBlock"),
                                   ("previous", "blocks/1/block.json", "broken chain"),
                                   ("bytes", "blocks/0/block.json", "integrity"),
                                   ("netA", "summary.json", "summary")):
            with self.subTest(field=name):
                folder = self.root / ("broken-" + name)
                shutil.copytree(source, folder)
                obj = read_json(folder / file)
                if name in ("lastBlock", "previous"):
                    obj[name]["sha256"] = "0" * 64
                elif name == "bytes":
                    obj["files"]["experience.ndjson"]["bytes"] += 1
                elif name in ("nextBlock", "netA"):
                    obj[name] -= 1
                else:
                    obj[name] = "changed"
                write(folder / file, obj)
                with self.assertRaisesRegex(ValueError, reason):
                    read_series(folder, config, {}, set())

    def test_role_mismatch_is_rejected_before_launching_the_first_table(self):
        job = read_json(self.root / "job.json")
        job["series"][-1]["trainable"] = ["A"]
        for row in job["series"]:
            row["directory"] = "unplayed/" + row["seriesId"]
        file = self.root / "wrong-roles.json"
        write(file, job)
        with self.assertRaisesRegex(RuntimeError, "Series model: incompatible training roles"):
            java("run", str(file))
        self.assertFalse((self.root / "unplayed").exists())

    def test_java_rejects_bad_masked_probability_and_generation_checksum(self):
        folder = self.root / "bad-probes"
        folder.mkdir()
        graph = folder / "model.onnx"
        shutil.copyfile(self.graph, graph)
        probes = read_json(self.root / "probes.json")
        probes[0]["probabilities"][1] = 1e-10
        write(folder / "probes.json", probes)
        with self.assertRaisesRegex(RuntimeError, "Nonzero masked probe probability"):
            java("verify", str(graph), "G0", self.model["modelSha256"])
        with self.assertRaisesRegex(RuntimeError, "modelSha256 mismatch"):
            java("verify", str(graph), "G0", "0" * 64)
