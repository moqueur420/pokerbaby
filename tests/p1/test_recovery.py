"""ПЛ-01–03. Real process stops, a single writer and atomic publication."""

from contextlib import ExitStack
import csv
import errno
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from filelock import FileLock
import torch

from pokerbaby_train import competition, history, plan, selection
from pokerbaby_train.experiment import execute
from pokerbaby_train.plan import read_json
from pokerbaby_train.runtime import ROOT, file_sha


def metrics(path):
    rows = [json.loads(line) for line in (path / "metrics.ndjson").read_bytes().splitlines()]
    for row in rows:
        del row["performance"]
    return rows


def state(path, k):
    return torch.load(path / f"generations/G{k}/state.pt", weights_only=True, map_location="cpu")


def write(path, data):
    path.write_text(json.dumps(data), encoding="utf-8")


class RecoveryTest(unittest.TestCase):
    profile_file = "smoke.json"

    @classmethod
    def setUpClass(cls):
        storage = tempfile.TemporaryDirectory()
        cls.addClassCleanup(storage.cleanup)
        cls.root = Path(storage.name)
        cls.source = cls.root / "plan.json"
        config = read_json(ROOT / "examples/p1" / cls.profile_file)
        # Give the child time to observe a confirmed prefix before the series finishes.
        config.update(pairsPerIteration=40)
        config["simulation"].update(threads=1, blockSize=1)
        write(cls.source, config)
        cls.clean = cls.root / "clean"
        cls.reference = execute("train", cls.clean, cls.source)

    def interrupt(self, path, phase, code):
        child = subprocess.run([sys.executable, "-B", "-c",
                                "import runpy; runpy.run_path('tests/p1/interrupt.py', run_name='__main__')",
                                phase, str(path), str(self.source)], cwd=ROOT, capture_output=True, timeout=180)
        self.assertEqual(code, child.returncode, child.stderr.decode(errors="replace"))

    def test_real_stops_mid_series_mid_optimizer_and_after_publication(self):
        path = self.root / "stopped"
        self.interrupt(path, "collection", 71)
        folder = path / "series/i0000-00"
        run_id = read_json(folder / "manifest.json")["runId"]
        self.assertEqual("RUNNING", read_json(folder / "manifest.json")["status"])
        prefix = read_json(folder / "checkpoint.json")["nextBlock"]
        self.assertTrue(0 < prefix < 20)
        hashes = {p: (p.stat().st_mtime_ns, file_sha(p)) for b in range(prefix)
                  for p in (folder / f"blocks/{b}").iterdir()}
        pointer = read_json(path / "current.json")
        self.assertEqual(0, pointer["generation"])
        self.assertEqual([], pointer["consumedSeries"])
        self.interrupt(path, "gradient", 72)
        manifest = read_json(folder / "manifest.json")
        self.assertEqual(run_id, manifest["runId"])
        self.assertEqual("COMPLETED", manifest["status"])
        self.assertEqual([0, prefix], [attempt["fromBlock"] for attempt in manifest["attempts"]])
        self.assertEqual(hashes, {p: (p.stat().st_mtime_ns, file_sha(p)) for p in hashes})
        self.assertEqual(pointer, read_json(path / "current.json"))
        self.assertFalse((path / "generations/G1").exists())
        self.interrupt(path, "publication", 73)
        point = read_json(path / "current.json")
        self.assertEqual(1, point["nextIteration"])
        self.assertEqual(6, len(point["consumedSeries"]))
        self.assertEqual(run_id, point["consumedSeries"][0]["runId"])
        self.assertEqual([], metrics(path))  # Publication reached disk just before the metric append.
        result = execute("resume", path)
        self.assertEqual(self.reference["tensorSha256"], result["tensorSha256"])
        self.assertEqual(160, result["hands"])
        self.assertEqual(metrics(self.clean), metrics(path))
        clean_run = read_json(self.clean / "run.json")
        resumed_run = read_json(path / "run.json")
        for key in ("config", "plan", "series", "selection"):
            self.assertEqual(clean_run[key], resumed_run[key])
        for iteration in clean_run["series"]:
            for entry in iteration:
                relative = Path(entry["directory"]) / "results.sha256"
                self.assertEqual((self.clean / relative).read_bytes(), (path / relative).read_bytes())
        final = read_json(path / "current.json")
        self.assertEqual(2, final["nextIteration"])
        self.assertEqual(13, len(set(s["runId"] for s in final["consumedSeries"])))
        self.assertEqual(13, len(set(s["seriesId"] for s in final["consumedSeries"])))
        for k in range(3):
            saved = state(path, k)
            self.assertEqual({"network", "optimizer", "python", "torch", "shuffle"}, set(saved))
            torch.testing.assert_close(state(self.clean, k), saved, rtol=0, atol=0)
        self.assertEqual(result, execute("resume", path))
        self.assertEqual(2, len(metrics(path)))

    def test_no_space_during_state_save_and_pointer_replace(self):
        path = self.root / "disk-full"
        original_save, replace = torch.save, os.replace

        def fail_save(obj, target, *args, **kwargs):
            if getattr(target, "name", "").endswith("state.pt") and (path / "current.json").exists():
                target.write(b"short write")
                raise OSError(errno.ENOSPC, "disk full while saving")
            return original_save(obj, target, *args, **kwargs)

        with patch("torch.save", fail_save), self.assertRaisesRegex(OSError, "disk full while saving"):
            execute("train", path, self.source)
        first = (path / "current.json").read_bytes()
        self.assertEqual(0, read_json(path / "current.json")["generation"])
        self.assertFalse((path / "generations/G1").exists())
        torch.testing.assert_close(state(self.clean, 0), state(path, 0), rtol=0, atol=0)

        def fail_replace(source, dest):
            if dest == path / "current.json":
                raise OSError(errno.ENOSPC, "disk full during publication")
            return replace(source, dest)

        with patch("os.replace", fail_replace), self.assertRaisesRegex(OSError, "disk full during publication"):
            execute("resume", path)
        self.assertTrue((path / "generations/G1").is_dir())
        self.assertEqual(first, (path / "current.json").read_bytes())
        torch.testing.assert_close(state(self.clean, 0), state(path, 0), rtol=0, atol=0)
        result = execute("resume", path)
        self.assertEqual(self.reference["tensorSha256"], result["tensorSha256"])
        self.assertEqual(metrics(self.clean), metrics(path))
        torch.testing.assert_close(state(self.clean, 2), state(path, 2), rtol=0, atol=0)

    def test_busy_writer_and_modified_immutable_files(self):
        path = self.root / "conflicts"
        shutil.copytree(self.clean, path)
        with FileLock(path / ".training.lock", timeout=0), self.assertRaisesRegex(ValueError, "busy"):
            execute("resume", path)
        with self.assertRaisesRegex(ValueError, "not empty"):
            execute("train", path, self.source)
        pointer = (path / "current.json").read_bytes()
        for relative, message in (("generations/G0/model.onnx", "checksum"),
                                  ("generations/G2/state.pt", "checksum"),
                                  ("generations/G1/probes.json", "checksum"),
                                  ("iteration-0001.json", "iteration or model"),
                                  ("configs/i0001-06.json", "series changed"),
                                  ("run.json", "plan or series"),
                                  ("series/i0001-06/blocks/0/experience.ndjson", "integrity")):
            with self.subTest(file=relative):
                file = path / relative
                original = file.read_bytes()
                if file.suffix == ".json" and relative != "generations/G1/probes.json":
                    obj = read_json(file)
                    if relative == "run.json":
                        obj["plan"]["ppo"]["epochs"] += 1
                    elif relative.startswith("configs"):
                        obj["seed"] = "0"
                    else:
                        obj["series"][0]["trainable"] = ["A"]
                    write(file, obj)
                else:
                    file.write_bytes(original[:-1] + bytes([original[-1] ^ 1]))
                with self.assertRaisesRegex(ValueError, message):
                    execute("resume", path)
                self.assertEqual(pointer, (path / "current.json").read_bytes())
                file.write_bytes(original)
        self.assertEqual(self.reference, {**execute("resume", path), "run": self.reference["run"]})

    def test_plan_resume_checks_environment_before_creating_a_generation(self):
        path = self.root / "plan-only"
        prepared = execute("plan", path, self.source)
        file = path / "run.json"
        original = file.read_bytes()
        for field in ("codeSha256", "buildSha256", "schemas", "determinism", "device"):
            with self.subTest(field=field):
                run = json.loads(original)
                run["environment"][field] = "changed"
                write(file, run)
                with self.assertRaisesRegex(ValueError, "environment." + field):
                    execute("resume", path)
                self.assertFalse((path / "generations").exists())
                self.assertFalse((path / "series").exists())
        file.write_bytes(original)
        result = execute("resume", path)
        self.assertEqual(prepared["experimentId"], result["experimentId"])
        self.assertEqual(self.reference["tensorSha256"], result["tensorSha256"])
        self.assertEqual(metrics(self.clean), metrics(path))

    def assert_history(self, path):
        run = read_json(path / "run.json")
        competition.inspect(path, run)

        def snapshot():
            return {f: (f.stat().st_mtime_ns, file_sha(f)) for f in path.rglob("*") if f.is_file()}

        def reject(files, change, reason):
            with ExitStack() as edits:
                for file in files:
                    original = file.read_bytes()
                    edits.callback(file.write_bytes, original)
                    file.write_bytes(change(original))
                with self.assertRaisesRegex(ValueError, reason):
                    history.verify(path, run)

        def shift_payouts(data):
            # Keep each row zero-sum and preserve the score against this opponent.
            rows = data.splitlines()
            for i, delta in ((1, 1), (2, -1)):
                prefix, a, b = rows[i].rsplit(b",", 2)
                rows[i] = prefix + f",{int(a) + delta},{int(b) - delta}".encode()
            return b"\n".join(rows)

        saved = snapshot()
        with patch("pokerbaby_train.series.java", side_effect=AssertionError), \
                patch("pokerbaby_train.checkpoints.Archive.restore", side_effect=AssertionError), \
                patch("torch.optim.Adam", side_effect=AssertionError):
            self.assertEqual({"trainingHands": 160, "selectionHands": 60, "inputHashesRechecked": 2,
                              "series": 28}, history.verify(path, run))
            self.assertEqual(saved, snapshot())
            # Matching forged copies must still disagree with the actual decisions in PB1.
            point = path / "generations/G1/checkpoint.json"
            digest = read_json(point)["metrics"]["inputSha256"].encode()
            reject([point, path / "metrics.ndjson"], lambda data: data.replace(digest, b"0" * 64), "inputSha256")
            block = path / run["series"][0][0]["directory"] / "blocks/0/experience.ndjson"
            reject([block], lambda data: data + b"!", "integrity check failed for experience.ndjson")
            reject([path / "selection/G0/pairs.csv"], shift_payouts, "sealed payouts")

    def test_paired_selection_is_separate_and_never_used_for_ppo(self):
        path = self.root / "selection"
        source = self.root / "with-selection.json"
        # Keep the smoke training streams but leave the original P1.8 final seed reserved.
        evaluation = {"profile": "paired-v1", "finalSeed": "101"}
        write(source, {**read_json(self.source), "evaluation": evaluation})
        expanded = plan._evaluation(evaluation, "42")
        # Compress only the control budget. The PPO experience must match the clean run exactly.
        with patch("pokerbaby_train.plan._evaluation", return_value={
                **expanded, "everyIterations": 1, "selectionPairsPerBot": 2}):
            result = execute("train", path, source)
            self.assertEqual(result, execute("resume", path))
            self.assertEqual(60, result["selectionHands"])
            self.assertEqual(self.reference["tensorSha256"], result["tensorSha256"])
            self.assertEqual(metrics(self.clean), metrics(path))
            self.assertTrue(all(entry["seriesId"].startswith("i") for entry in
                                read_json(path / "current.json")["consumedSeries"]))
            keys = None
            scores = []
            for k in range(3):
                folder = path / f"selection/G{k}"
                report = read_json(folder / "report.json")
                with (folder / "pairs.csv").open(encoding="utf-8", newline="") as stream:
                    rows = list(csv.DictReader(stream))
                self.assertEqual(20, len(rows))
                self.assertEqual({expanded["selectionSeed"]}, {row["seed"] for row in rows})
                self.assertEqual({report["modelSha256"]}, {row["modelSha256"] for row in rows})
                self.assertTrue(all(int(row["netA"]) + int(row["netB"]) == 0 for row in rows))
                self.assertEqual(report["netA"], sum(int(row["netA"]) for row in rows))
                self.assertEqual(report["netA"] / len(rows), report["bbPer100"])
                self.assertTrue(all(row["trainableDecisions"] == 0 for row in report["series"].values()))
                scores.append(report)
                current = [(row["opponentId"], row["unit"], row["leg"]) for row in rows]
                if keys is not None:
                    self.assertEqual(keys, current)
                keys = current
            self.assertEqual(selection.best(scores)["generation"], result["candidate"]["generation"])
            self.assertEqual(1, selection.best([{"netA": 10, "generation": 0}, {"netA": 2, "generation": 2},
                                                {"netA": 2, "generation": 1}])["generation"])
            self.assert_history(path)
            with (path / "selection/G0/pairs.csv").open("ab") as out:
                out.write(b"!")
            with self.assertRaisesRegex(ValueError, "selection checksum"):
                execute("resume", path)


class RangeRecoveryTest(RecoveryTest):
    """РД-09–16. Repeat real stops with the v2 graph and the same CPU guarantees."""

    profile_file = "range169-smoke.json"

    def test_paired_selection_is_separate_and_never_used_for_ppo(self):
        source = self.root / "with-selection.json"
        ref_config = self.root / "original.json"
        path, reference = self.root / "selection", self.root / "original"
        config = {**read_json(self.source), "evaluation": "paired-v1"}
        write(source, config)
        # This synthetic reference must not reserve the historical P1.8 final seed.
        old = {**config, "planVersion": 1, "seed": "42",
               "evaluation": {"profile": "paired-v1", "finalSeed": "102"}}
        del old["policyProfile"]
        write(ref_config, old)
        evaluate = plan._evaluation

        def reduced(value, seed, version=1):
            return {**evaluate(value, seed, version), "everyIterations": 1, "selectionPairsPerBot": 2}

        def snapshot(folder):
            return {f: (f.stat().st_mtime_ns, file_sha(f)) for f in folder.rglob("*") if f.is_file()}

        with patch.object(plan, "_evaluation", reduced):
            execute("train", reference, ref_config)
            saved = snapshot(reference)
            with self.assertRaisesRegex(ValueError, "separate directories"):
                execute("plan", reference / "nested", source, reference_run=reference)
            with self.assertRaisesRegex(ValueError, "overlaps reference"):
                write(source, {**config, "seed": old["seed"]})
                execute("plan", path, source, reference_run=reference)
            write(source, config)
            legacy = read_json(reference / "selection.json")["candidate"]
            onnx = reference / f"generations/G{legacy['generation']}/model.onnx"
            original = onnx.read_bytes()
            onnx.write_bytes(original + b"!")
            with self.assertRaisesRegex(ValueError, "model checksum"):
                execute("plan", path, source, reference_run=reference)
            self.assertFalse(path.exists())
            onnx.write_bytes(original)
            os.utime(onnx, ns=(onnx.stat().st_atime_ns, saved[onnx][0]))

            with patch("pokerbaby_train.report.write", side_effect=OSError(errno.ENOSPC, "disk full")), \
                    self.assertRaisesRegex(OSError, "disk full"):
                execute("train", path, source, reference_run=reference)
            self.assertFalse((path / "candidate.json").exists())
            self.assertIn("disk full", read_json(path / "diagnostics/checks.json")["errors"][0])
            hashes = {p: (p.stat().st_mtime_ns, file_sha(p)) for p in path.rglob("results.sha256")}
            self.assertEqual(13 + 15, len(hashes))
            result = execute("resume", path)
            self.assertEqual(self.reference["tensorSha256"], result["tensorSha256"])
            self.assertEqual(metrics(self.clean), metrics(path))
            self.assertEqual(60, result["selectionHands"])
            self.assertEqual(160, result["hands"])
            checks = read_json(path / "diagnostics/checks.json")
            self.assertEqual(3 * 5304, sum(g["positions"] for g in checks["generations"]))
            self.assertEqual(0, checks["selection"]["trainableDecisions"])
            self.assertEqual(0, sum(g["mismatches"] for g in checks["generations"]))
            candidate = path / "candidate.json"
            sealed = read_json(candidate)
            self.assertEqual("AWAITING_P1_8", sealed["status"])
            self.assertEqual(legacy["modelSha256"], sealed["reference"]["modelSha256"])
            self.assertEqual(result["candidate"]["modelSha256"], sealed["modelSha256"])
            self.assertNotEqual(sealed["comparisonSeed"], sealed["finalSeed"])
            for name, digest in sealed["artifacts"].items():
                self.assertEqual(digest, file_sha(path / name))
            mtimes = {name: (path / name).stat().st_mtime_ns for name in sealed["artifacts"]}
            self.assertEqual(result, execute("resume", path))
            self.assertEqual(sealed, read_json(candidate))
            self.assertEqual(mtimes, {name: (path / name).stat().st_mtime_ns for name in sealed["artifacts"]})
            self.assertEqual(hashes, {p: (p.stat().st_mtime_ns, file_sha(p)) for p in hashes})
            self.assertEqual(saved, snapshot(reference))
            self.assert_history(path)
            with (path / "diagnostics/G0/ranges.json").open("ab") as out:
                out.write(b"!")
            with self.assertRaisesRegex(ValueError, "artifact checksum"):
                execute("resume", path)

    def test_version_two_rejects_profile_encoder_and_receipt_changes(self):
        path = self.root / "invalid-v2"
        shutil.copytree(self.clean, path)
        self.assertFalse((path / "candidate.json").exists())
        self.assertFalse((path / "selection.json").exists())
        for name, key, value, message in (
                ("generations/G1/checkpoint.json", "policyProfile", plan.BASELINE, "policyProfile"),
                ("generations/G1/checkpoint.json", "encoding", {}, "encoding"),
                ("iteration-0000.collected.json", "jobSha256", "0" * 64, "jobSha256")):
            file = path / name
            data = file.read_bytes()
            write(file, {**json.loads(data), key: value})
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, message):
                execute("resume", path)
            file.write_bytes(data)
