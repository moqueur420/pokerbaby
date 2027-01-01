"""B01. Historical verification is read-only, even for an incomplete collection."""

import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from pokerbaby_train import series


class HistoryTest(unittest.TestCase):
    def test_invalid_or_missing_receipt_never_starts_simulation(self):
        task = {"iteration": 0, "purpose": "training", "series": []}
        with tempfile.TemporaryDirectory() as folder, \
                patch.object(series, "java", side_effect=AssertionError), \
                patch.object(series, "write_json", side_effect=AssertionError):
            root = Path(folder)
            job = root / "iteration-0000.json"
            receipt = root / "iteration-0000.collected.json"

            def verify():
                series.collect(root, task, False, {}, set(), verify=True, replay=True)

            with self.assertRaises(FileNotFoundError):
                verify()
            self.assertFalse(job.exists())
            job.write_text(json.dumps(task), encoding="utf-8")
            with self.assertRaises(FileNotFoundError):
                verify()
            self.assertFalse(receipt.exists())
            receipt.write_bytes(b"null")
            with self.assertRaisesRegex(ValueError, "collection receipt"):
                verify()
            self.assertEqual(b"null", receipt.read_bytes())
