"""B01. Protect release directories and pin the source revision of every new run."""

from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from pokerbaby_train import experiment, registry, runtime
from pokerbaby_train.checkpoints import write_json
from pokerbaby_train.plan import read_json


class ProtectionTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.path = self.root / "new"
        self.source = runtime.ROOT / "examples/p1/smoke.json"
        self.revision = "a" * 40
        environment = {"device": "cpu", "java": {"revision": self.revision}, "codeSha256": "original"}
        self.doctor = self.enterContext(patch.object(experiment, "doctor", return_value=environment))
        self.git = self.enterContext(patch.object(runtime.subprocess, "check_output", return_value=self.revision))

    def assert_protected(self, path):
        with patch("filelock.FileLock") as lock, patch.object(runtime, "_packages") as packages:
            for command in ("plan", "train", "resume"):
                with self.subTest(command=command, path=path), self.assertRaisesRegex(ValueError, "protected archive"):
                    experiment.execute(command, path, self.source)
            with self.assertRaisesRegex(ValueError, "protected archive"):
                runtime.doctor("cpu", path)
            lock.assert_not_called()
            packages.assert_not_called()
            self.doctor.assert_not_called()

    def test_reserved_paths_are_protected_even_before_restore(self):
        archive = self.root / "run01"
        with patch.object(registry, "protected_roots", return_value=(archive,)):
            self.assert_protected(archive)
            self.assert_protected(self.root / "child/../run01/generations/new")
        self.assertEqual([], list(self.root.iterdir()))

    def test_moved_archive_and_descendants_are_read_only(self):
        archive = self.root / "copied"
        archive.mkdir()
        write_json(archive / "run.json", {"experimentId": next(iter(registry.protected_ids()))})
        self.assert_protected(archive)
        self.assert_protected(archive / "nested")
        self.assertEqual([archive / "run.json"], list(archive.iterdir()))

    def test_resume_rejects_a_hard_link_before_lock_truncation(self):
        experiment.execute("plan", self.path, self.source)
        archive_file = self.root / "original.onnx"
        archive_file.write_bytes(b"untouched")
        lock = self.path / ".training.lock"
        lock.unlink(missing_ok=True)
        lock.hardlink_to(archive_file)
        self.doctor.reset_mock()
        with self.assertRaisesRegex(ValueError, "linked training lock"):
            experiment.execute("resume", self.path)
        self.assertEqual(archive_file.read_bytes(), b"untouched")
        self.doctor.assert_not_called()

    def test_seed_reservations_apply_to_plan_train_and_resume_before_lock(self):
        with patch.object(registry, "check_seeds", side_effect=ValueError("reserved")), patch("filelock.FileLock") as lock:
            for command in ("plan", "train"):
                with self.assertRaisesRegex(ValueError, "reserved"):
                    experiment.execute(command, self.path, self.source)
            self.assertFalse(self.path.exists())
            lock.assert_not_called()
        experiment.execute("plan", self.path, self.source)
        with patch.object(registry, "check_seeds", side_effect=ValueError("reserved")), \
                patch("filelock.FileLock") as lock, self.assertRaisesRegex(ValueError, "reserved"):
            experiment.execute("resume", self.path)
        lock.assert_not_called()

    def test_stale_java_cannot_publish_a_plan(self):
        self.git.return_value = "b" * 40
        with self.assertRaisesRegex(RuntimeError, "Java revision"):
            experiment.execute("plan", self.path, self.source)
        self.assertFalse((self.path / "run.json").exists())
        self.assertFalse((self.path / "configs").exists())

    def test_removing_revision_cannot_turn_a_current_plan_into_a_legacy_run(self):
        experiment.execute("plan", self.path, self.source)
        file = self.path / "run.json"
        run = read_json(file)
        del run["gitRevision"]
        write_json(file, run, replace=True)
        with patch.object(experiment, "_train") as train, self.assertRaisesRegex(ValueError, "gitRevision"):
            experiment.execute("resume", self.path)
        train.assert_not_called()
        self.assertFalse((self.path / "generations").exists())

    def test_revision_and_original_environment_checks_precede_training(self):
        experiment.execute("plan", self.path, self.source)
        file = self.path / "run.json"
        run = read_json(file)
        self.assertEqual(self.revision, run["gitRevision"])
        self.git.return_value = "b" * 40
        with self.assertRaisesRegex(RuntimeError, "Git HEAD"):
            experiment.execute("resume", self.path)
        self.git.return_value = self.revision
        write_json(file, {**run, "gitRevision": "b" * 40}, replace=True)
        with self.assertRaisesRegex(ValueError, "gitRevision changed"):
            experiment.execute("resume", self.path)
        # A legacy plan still passes through the original exact environment comparison.
        del run["gitRevision"]
        run["environment"]["codeSha256"] = "old"
        write_json(file, run, replace=True)
        with patch.object(registry, "check_seeds") as seeds, self.assertRaisesRegex(ValueError, "environment.codeSha256"):
            experiment.execute("resume", self.path)
        seeds.assert_not_called()
        self.assertFalse((self.path / "generations").exists())
