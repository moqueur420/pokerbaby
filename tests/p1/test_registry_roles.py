"""B-01–03. Play two synthetic G40 graphs through the real paired Java evaluator."""

from pathlib import Path
import tempfile
import unittest
import uuid

import torch

from pokerbaby_train.checkpoints import write_json
from pokerbaby_train.experience import read_series
from pokerbaby_train.plan import BASELINE, RANGE169, config_for, expand, read_json
from pokerbaby_train.policy import export, make_network
from pokerbaby_train.registry import ModelKey, ModelRegistry
from pokerbaby_train.runtime import ROOT, file_sha, java
from pokerbaby_train.series import layout


def register_policy(registry, root, profile, action):
    folder = root / profile / "G40"
    folder.mkdir(parents=True)
    network = make_network(42, "cpu", profile)
    with torch.no_grad():
        network.policy.weight.zero_()
        network.policy.bias.fill_(-60)
        network.policy.bias[action] = 60
    export(network, folder)
    key = ModelKey(str(uuid.uuid4()), profile, 40, file_sha(folder / "model.onnx"))
    registry.add(key, folder, file_sha(folder / "probes.json"))
    return key


class RegistryRolesTest(unittest.TestCase):
    def test_two_g40_graphs_keep_their_actions_and_payouts_across_seat_swap(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            registry = ModelRegistry()
            a = register_policy(registry, root, BASELINE, 0)  # Fold to any bet.
            b = register_policy(registry, root, RANGE169, 3)  # Open with a minimum raise.
            self.assertNotEqual(a.agent_id, b.agent_id)
            originals = {path: file_sha(path) for path in root.glob("*/G40/*")}
            models = {key.agent_id: registry.descriptor(key, root) for key in (a, b)}
            settings = expand(read_json(ROOT / "examples/p1/smoke.json"))
            config = config_for(settings, a.agent_id, b.agent_id, "42", 1)
            series = layout([(40, "roles", config)], selection=True)["40"]
            (root / "configs").mkdir()
            write_json(root / series[0]["config"], config)
            job = root / "job.json"
            write_json(job, {"experimentId": "roles", "iteration": 40, "purpose": "selection",
                             "simulation": settings["simulation"], "models": list(models.values()),
                             "series": series})
            folder = root / series[0]["directory"]

            # A graph can change after the job was prepared. Neither reader may start play.
            graph = root / RANGE169 / "G40/model.onnx"
            original = graph.read_bytes()
            graph.write_bytes(original[:-1] + bytes([original[-1] ^ 1]))
            with self.assertRaises(ValueError):
                registry.descriptor(b, root)
            with self.assertRaisesRegex(RuntimeError, "modelSha256 mismatch"):
                java("run", str(job))
            self.assertFalse(folder.exists())
            graph.write_bytes(original)

            java("run", str(job))
            decisions, ends = [], []
            samples, summary = read_series(folder, config, models, set(),
                                           on_decision=decisions.append, on_end=ends.append)
            self.assertEqual([], samples)
            self.assertEqual([(0, "A", a.model_sha256, "FOLD"),
                              (1, "B", b.model_sha256, "RAISE"),
                              (1, "A", a.model_sha256, "FOLD")],
                             [(row["leg"], row["player"], row["agent"]["modelSha256"], row["action"]["type"])
                              for row in decisions])
            self.assertEqual([(0, 1, -50, 50), (1, 0, -100, 100)],
                             [(row["seatA"], row["seatB"], row["netA"], row["netB"]) for row in ends])
            self.assertEqual((-150, 150), (summary["netA"], summary["netB"]))
            self.assertEqual(originals, {path: file_sha(path) for path in originals})
