"""B01. The trust anchors and negative cases must also work on a checkout without archives."""

from dataclasses import replace
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from pokerbaby_train import experiment, plan, registry, runtime
from pokerbaby_train.policy import export
from pokerbaby_train.registry import ModelKey, ModelRegistry


class RegistryTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.key = ModelKey("first", plan.BASELINE, 40, "a" * 64)

    def test_release_contains_distinct_g40s_and_published_winners(self):
        first, second = registry._lock()["runs"]
        self.assertEqual(["run01", "range169-01"], [first["directory"], second["directory"]])
        self.assertEqual([(40, "3182144cccbd1c9ab15ce97f917bb8b1691333dc4cb2681b7b7cdd0ec40be701"),
                          (60, "0560789539325fc31df6f5e616217b02765855db49939eef5157f3c6598c3d59")],
                         [(d["candidateGeneration"], registry._identity(d)["modelSha256"]) for d in (first, second)])
        for entry in first, second:
            self.assertEqual([0, 40, 60], [m["generation"] for m in entry["models"]])
        self.assertNotEqual(first["models"][1]["modelSha256"], second["models"][1]["modelSha256"])

    def test_all_identity_fields_and_all_three_sog_hashes_matter(self):
        variants = [self.key, replace(self.key, experiment_id="second"), replace(self.key, profile=plan.RANGE169),
                    replace(self.key, generation=0), replace(self.key, model_sha256="b" * 64)]
        with self.assertRaises(ValueError):
            replace(self.key, profile="sog-hunl-v1")
        sog = replace(self.key, profile="sog-hunl-v1", search_sha256="1" * 64,
                      abstraction_sha256="2" * 64, runtime_sha256="3" * 64)
        variants.extend([sog, replace(sog, search_sha256="4" * 64), replace(sog, abstraction_sha256="5" * 64),
                         replace(sog, runtime_sha256="6" * 64)])
        self.assertEqual(len(variants), len({key.agent_id for key in variants}))
        models = ModelRegistry()
        for key in variants:
            models.add(key, self.root, "a" * 64)
        for key in (self.key, "G40"):
            with self.assertRaises(ValueError):
                models.add(key, self.root, "a" * 64)
        with self.assertRaisesRegex(ValueError, "SoG"):
            models.descriptor(sog, self.root)

    def test_missing_archives_and_corrupted_run_fail_before_inference(self):
        with patch.object(runtime, "java") as java:
            with self.assertRaisesRegex(ValueError, "BLOCKED_ARTIFACTS"):
                registry.verify_baseline(self.root)
            self.assertEqual([], list(self.root.iterdir()))
            for name in ("run01", "range169-01"):
                (self.root / name).mkdir()
                (self.root / name / "run.json").write_bytes(b"{}")
            with self.assertRaisesRegex(ValueError, "run.json: checksum"):
                registry.verify_baseline(self.root)
            java.assert_not_called()

    def test_substituting_a_pin_or_reservation_cannot_redefine_the_release(self):
        file = self.root / "models.lock.json"
        for field in ("modelSha256", "finalSeed"):
            lock = registry._lock()
            first = lock["runs"][0]
            target = first["reservedSeeds"] if field == "finalSeed" else first["models"][1]
            target[field] = "0" * len(target[field])
            file.write_text(json.dumps(lock), encoding="utf-8")
            with patch.object(registry, "LOCK", file), self.assertRaisesRegex(ValueError, "checksum"):
                registry.protected_roots()

    def test_all_final_seeds_block_new_training_and_selection_before_writes(self):
        examples = runtime.ROOT / "examples/p1"
        settings = plan.expand(plan.read_json(examples / "smoke.json"))
        for seed in ("4991888480133616997", "8224881525523505894", "-790644798132117291"):
            with self.assertRaisesRegex(ValueError, "reserved"):
                registry.check_seeds(settings, [(0, "test", {"seed": seed})])
            for role in ("selectionSeed", "finalSeed", "comparisonSeed"):
                with self.assertRaisesRegex(ValueError, "reserved"):
                    registry.check_seeds({**settings, "evaluation": {role: seed}}, [])
        # The default v1 paired config derives a reserved seed from 42.
        with patch.object(experiment, "doctor") as doctor, self.assertRaisesRegex(ValueError, "4991888480133616997"):
            experiment.execute("train", self.root / "new", examples / "train.json")
        doctor.assert_not_called()
        self.assertEqual([], list(self.root.iterdir()))

    def test_changed_probes_and_reexport_are_rejected(self):
        graph, probes = self.root / "model.onnx", self.root / "probes.json"
        graph.write_bytes(b"original")
        probes.write_bytes(b"[]")
        key = replace(self.key, model_sha256=runtime.file_sha(graph))
        models = ModelRegistry()
        models.add(key, self.root, runtime.file_sha(probes))
        probes.write_bytes(b"[!")
        with self.assertRaisesRegex(ValueError, "probes.json: checksum"):
            models.descriptor(key, self.root)
        with self.assertRaisesRegex(ValueError, "overwrite"):
            export(None, self.root)
        self.assertEqual(b"original", graph.read_bytes())
        self.assertEqual(b"[!", probes.read_bytes())
