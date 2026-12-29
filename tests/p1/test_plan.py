"""Plan validation and preflight checks for P1.1. No GPU required."""

from copy import deepcopy
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from pokerbaby_train.experiment import execute
from pokerbaby_train.plan import BASELINE, RANGE169, expand, read_json, reservations, selection_configs, series_configs, stream
from pokerbaby_train.runtime import ROOT, select_device

EXAMPLES = ROOT / "examples/p1"


class PlanTest(unittest.TestCase):
    def setUp(self):
        self.short = read_json(EXAMPLES / "smoke.json")
        self.long = read_json(EXAMPLES / "train.json")

    def test_profiles_expand_all_series_and_independent_streams(self):
        short = expand(self.short)
        self.assertEqual(len(set(short["streams"].values())), 3)
        self.assertEqual(short["ppo"]["learningRate"], 0.0003)
        self.assertEqual(short["ppo"]["epochs"], 4)
        series = list(series_configs(short))
        self.assertEqual(series, list(series_configs(expand(self.short))))
        self.assertEqual(len(series), 13)
        self.assertEqual([s["units"] for k, _, s in series if k == 0], [10, 2, 2, 2, 2, 2])
        self.assertEqual([s["units"] for k, _, s in series if k == 1], [10, 1, 1, 1, 1, 1, 5])
        self.assertEqual(series[-1][-1]["agentB"], "G0")
        self.assertEqual(sum(s["units"] * 2 for _, _, s in series), 80)
        full = expand(self.long)
        series = list(series_configs(full))
        self.assertEqual(100, full["iterations"])
        self.assertEqual(400_000, sum(s["units"] * 2 for _, _, s in series))
        seeds = {s["seed"] for _, _, s in series}
        self.assertEqual(len(series), len(seeds))
        self.assertTrue(all(-2**63 <= int(seed) < 2**63 for seed in seeds))
        self.assertNotIn(full["evaluation"]["selectionSeed"], seeds)
        self.assertNotIn(full["evaluation"]["finalSeed"], seeds)
        self.assertEqual(full["evaluation"]["everyIterations"], 10)
        self.assertEqual(full["evaluation"]["finalPairsPerBot"], 20_000)
        self.assertEqual([s["agentB"] for k, _, s in series if k == 99][-5:], ["G98", "G97", "G96", "G95", "G94"])
        self.assertEqual(len(series), 1085)
        controls = list(selection_configs(full))
        self.assertEqual(55, len(controls))
        self.assertEqual(set(range(0, 101, 10)), {k for k, _, _ in controls})
        self.assertEqual(110_000, sum(2 * s["units"] for _, _, s in controls))
        self.assertEqual({full["evaluation"]["selectionSeed"]}, {s["seed"] for _, _, s in controls})
        self.assertEqual([], list(selection_configs(short)))
        for k in range(100):
            self.assertEqual(sum(s["units"] for i, _, s in series if i == k), full["pairsPerIteration"])

    def test_plan_publishes_all_configs_without_collecting_or_updating(self):
        with tempfile.TemporaryDirectory() as temp, patch("pokerbaby_train.experiment._train") as train:
            path = Path(temp)
            result = execute("plan", path, EXAMPLES / "smoke.json")
            run = read_json(path / "run.json")
            self.assertEqual(run["experimentId"], result["experimentId"])
            self.assertEqual(run["config"], self.short)
            self.assertEqual(run["plan"], expand(self.short))
            self.assertEqual(run["environment"]["requestedDevice"], "cpu")
            self.assertEqual(run["environment"]["device"], "cpu")
            self.assertTrue(run["environment"]["determinism"]["deterministicAlgorithms"])
            self.assertTrue(run["environment"]["java"]["jdk"].startswith("21."))
            for key in ("codeSha256", "buildSha256"):
                self.assertRegex(run["environment"][key], "^[a-f0-9]{64}$")
            for k, name, config in series_configs(run["plan"]):
                item, = [s for s in run["series"][k] if s["seriesId"] == name]
                self.assertEqual(read_json(path / item["config"]), config)
                self.assertFalse((path / item["directory"]).exists())
            self.assertFalse((path / "generations").exists())
            train.assert_not_called()

    def test_range_profiles_and_reserved_deals(self):
        short = expand(read_json(EXAMPLES / "range169-smoke.json"))
        full = expand(read_json(EXAMPLES / "range169-train.json"))
        self.assertEqual(stream("42", "p171-smoke"), short["seed"])
        self.assertEqual(stream("42", "p171-range169-v1"), full["seed"])
        self.assertEqual({"profile": "off"}, short["evaluation"])
        self.assertEqual([], list(selection_configs(short)))
        self.assertEqual(13, len(list(series_configs(short))))
        self.assertEqual(80, sum(2 * row["units"] for _, _, row in series_configs(short)))
        self.assertEqual(RANGE169, full["policyProfile"])
        self.assertEqual(297, full["encoding"]["internalWidth"])
        self.assertEqual({"-8278883281844801645": "selectionSeed", "8224881525523505894": "finalSeed",
                          "-790644798132117291": "comparisonSeed"}, reservations(full))
        old = expand(self.long)
        self.assertNotIn("policyProfile", old)
        self.assertNotIn("encoding", old)
        for key in ("ppo", "opponents", "pairsPerIteration", "iterations", "table"):
            self.assertEqual(old[key], full[key])
        training = list(series_configs(full))
        controls = list(selection_configs(full))
        self.assertEqual(1085, len(training))
        self.assertEqual(55, len(controls))
        self.assertEqual(400_000, sum(2 * row["units"] for _, _, row in training))
        self.assertEqual(110_000, sum(2 * row["units"] for _, _, row in controls))
        self.assertEqual({"-8278883281844801645"}, {row["seed"] for _, _, row in controls})
        used = {row["seed"] for _, _, row in series_configs(old)} | set(reservations(old))
        actual = {row["seed"] for _, _, row in training} | set(reservations(full))
        self.assertEqual(1088, len(actual))
        self.assertTrue(used.isdisjoint(actual))

    def test_reject_profile_mixing_and_colliding_comparison_deals(self):
        config = read_json(EXAMPLES / "range169-train.json")
        for profile in (BASELINE, RANGE169, None):
            with self.assertRaisesRegex(ValueError, "policyProfile"):
                expand({**self.long, "policyProfile": profile})
        for profile in (BASELINE, "unknown", None):
            with self.assertRaisesRegex(ValueError, "policyProfile"):
                expand({**config, "policyProfile": profile})
        with self.assertRaisesRegex(ValueError, "policyProfile"):
            expand({key: value for key, value in config.items() if key != "policyProfile"})
        with self.assertRaisesRegex(ValueError, "comparisonSeed"):
            expand({**self.long, "evaluation": {"profile": "paired-v1", "comparisonSeed": "1"}})
        full = expand(config)
        for key in ("selectionSeed", "finalSeed"):
            control = {"profile": "paired-v1", "comparisonSeed": full["evaluation"][key]}
            with self.assertRaisesRegex(ValueError, "comparisonSeed.*" + key):
                expand({**config, "evaluation": control})
        seed = next(series_configs(full))[2]["seed"]
        with self.assertRaisesRegex(ValueError, "i0000-00.*comparisonSeed"):
            list(series_configs(expand({**config, "evaluation": {"profile": "paired-v1", "comparisonSeed": seed}})))
        with tempfile.TemporaryDirectory() as temp, patch("pokerbaby_train.experiment.doctor") as check:
            path = Path(temp) / "unused"
            with self.assertRaisesRegex(ValueError, "requires --reference-run"):
                execute("train", path, EXAMPLES / "range169-train.json")
            for name in ("smoke.json", "train.json", "range169-smoke.json"):
                with self.assertRaisesRegex(ValueError, "only valid"):
                    execute("plan", path, EXAMPLES / name, reference_run=Path(temp))
            self.assertFalse(path.exists())
            check.assert_not_called()

    def test_round_robin_gives_extra_pairs_to_newest_opponents_and_caps_pool(self):
        series = list(series_configs(expand({**self.short, "iterations": 8})))
        for k, expected in ((2, [3, 2]), (3, [2, 2, 1]), (4, [2, 1, 1, 1]), (7, [1] * 5)):
            previous = [s for i, _, s in series if i == k][6:]
            self.assertEqual(expected, [s["units"] for s in previous])
            self.assertEqual([f"G{k - offset - 1}" for offset in range(len(expected))],
                             [s["agentB"] for s in previous])

    def test_strict_field_types_bounds_and_required_keys(self):
        cases = {
            "planVersion": [2, True, 1.0], "seed": [42, "+42", "01", "-0", str(2**63), str(-2**63 - 1)],
            "device": ["gpu"], "iterations": [False, 0, -1, 1.5], "pairsPerIteration": [0, 19, 2**63],
            "opponents": ["other"], "ppo": ["ppo-v2"], "evaluation": ["train"],
            "table.stacks": [[], [0, 0], [100, 200], [50, 50], [10**12 + 1] * 2, [True, True]],
            "table.smallBlind": [0, 101], "table.bigBlind": [-1, 10**12 + 1], "table.buttonSeat": [2],
            "simulation.threads": [0, 257], "simulation.blockSize": [0, 100_001],
            "simulation.maxTables": [0], "simulation.batchSize": [False, 0],
            "simulation.collectMillis": [0], "simulation.timeoutMillis": [0, 2**63],
            "unknown": [0], "table.extra": [1], "simulation.other": [True],
        }
        for key, values in cases.items():
            for value in values:
                with self.subTest(field=key, value=value):
                    config = deepcopy(self.short)
                    group, _, name = key.rpartition(".")
                    (config[group] if group else config)[name] = value
                    with self.assertRaisesRegex(ValueError, key):
                        expand(config)
        for key in self.short:
            with self.assertRaisesRegex(ValueError, key):
                expand({k: v for k, v in self.short.items() if k != key})

    def test_reject_duplicate_and_overlapping_assignments(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "duplicate.json"
            path.write_text('{"seed":"1","seed":"2"}', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "seed: duplicate"):
                read_json(path)
        seed = next(series_configs(expand(self.long)))[2]["seed"]
        self.long["evaluation"] = {"profile": "paired-v1", "selectionSeed": seed}
        with self.assertRaisesRegex(ValueError, "overlapping"):
            list(series_configs(expand(self.long)))
        self.long["evaluation"]["finalSeed"] = seed
        with self.assertRaisesRegex(ValueError, "finalSeed"):
            expand(self.long)

    def test_invalid_plan_and_occupied_directory_do_not_start_training(self):
        with tempfile.TemporaryDirectory() as temp, patch("pokerbaby_train.experiment.doctor") as check:
            root = Path(temp)
            source = root / "input.json"
            source.write_text(json.dumps({**self.short, "iterations": 0}), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "iterations"):
                execute("train", root / "unused", source)
            self.assertFalse((root / "unused").exists())
            original = source.read_bytes()
            with self.assertRaisesRegex(ValueError, "not empty"):
                execute("train", root, EXAMPLES / "smoke.json")
            self.assertEqual(list(root.iterdir()), [source])
            self.assertEqual(source.read_bytes(), original)
            source.write_text(json.dumps({**self.long, "iterations": 9}), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "no generation available"):
                execute("train", root / "unused", source)
            self.assertFalse((root / "unused").exists())
            check.assert_not_called()

    def test_selection_checks_actual_compute_and_never_falls_back_on_explicit_cuda(self):
        def probe(name):
            if name == "cuda":
                raise RuntimeError("test unavailable device")
            return {"device": name}

        with patch("pokerbaby_train.runtime._probe", side_effect=probe) as check:
            self.assertEqual(select_device("cpu")["device"], "cpu")
            check.assert_called_once_with("cpu")
            auto = select_device("auto")
            self.assertEqual(auto["device"], "cpu")
            self.assertIn("unavailable device", auto["fallbackReason"])
            with self.assertRaisesRegex(RuntimeError, "cuda"):
                select_device("cuda")
        with patch("pokerbaby_train.runtime._probe", return_value={"device": "cuda"}):
            self.assertEqual(select_device("auto"), {"device": "cuda"})

    def test_explicit_cuda_failure_never_creates_a_generation(self):
        with tempfile.TemporaryDirectory() as temp, patch("pokerbaby_train.runtime._probe",
                                                         side_effect=RuntimeError("test unavailable device")):
            root = Path(temp)
            source = root / "input.json"
            source.write_text(json.dumps({**self.short, "device": "cuda"}), encoding="utf-8")
            with self.assertRaisesRegex(RuntimeError, "cuda"):
                execute("train", root / "run", source)
            self.assertFalse((root / "run/generations").exists())
            self.assertFalse((root / "run/series").exists())
