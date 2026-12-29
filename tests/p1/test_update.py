"""P1.5. Settlement, GAE and PPO-Clip with independently known targets."""

import csv
import hashlib
import json
import math
import unittest

import torch

from pokerbaby_train.experience import hand_rewards
from pokerbaby_train.plan import PPO, read_json
from pokerbaby_train.policy import make_network, masked_policy, positions, tensor_sha
from pokerbaby_train.runtime import ROOT
from pokerbaby_train.update import _step, advantages, clipped_surrogate, normalize_advantages, update


class RewardTest(unittest.TestCase):
    def test_reference_pair_swaps_seats_and_pays_once(self):
        examples = ROOT / "examples/p0"
        config = read_json(examples / "config/pairs.json")
        with (examples / "expected/pairs.csv").open(encoding="utf-8") as source:
            pairs = csv.DictReader(source)
            pair = [next(pairs), next(pairs)]
        with (examples / "expected/hands.ndjson").open(encoding="utf-8") as source:
            hands = [json.loads(next(source)), json.loads(next(source))]

        for result, hand, expected in zip(pair, hands, (-0.5, 90.52), strict=True):
            seats = {p["id"]: p["seat"] for p in hand["players"]}
            net = int(result["netA"])
            end = {"type": "end", "leg": int(result["leg"]), "complete": True, "bigBlind": hand["bigBlind"],
                   "seatA": seats["A"], "seatB": seats["B"], "netA": net, "netB": -net,
                   "initialStacks": [p["stack"] for p in hand["players"]],
                   "finalStacks": [int(result["stack0"]), int(result["stack1"])]}
            rewards = hand_rewards(end, config)
            self.assertEqual(rewards, {"A": expected, "B": -expected})
            for player, seat in seats.items():
                steps = [{"value": 0.0} for e in hand["events"] if e["type"] == "action" and e["seat"] == seat]
                targets = [target for _, _, target in advantages(steps, rewards[player], PPO)]
                self.assertEqual(len(targets), len(steps))
                for distance, target in enumerate(reversed(targets)):
                    self.assertAlmostEqual(target, rewards[player] * 0.95**distance)
        with self.assertRaisesRegex(ValueError, "payout"):
            hand_rewards({**end, "netA": -net, "netB": net}, config)
        tie = {**end, "netA": 0, "netB": 0, "finalStacks": end["initialStacks"]}
        self.assertEqual(hand_rewards(tie, config), {"A": 0.0, "B": 0.0})

    def test_gae_stops_at_each_hand_before_normalizing(self):
        rows = [{"value": 0.25}, {"value": 0.5}]
        first = list(advantages(rows, 1.0, PPO))
        second = list(advantages([{"value": -0.5}], -12.0, PPO))
        self.assertEqual([a for _, a, _ in first + second], [0.725, 0.5, -11.5])
        self.assertEqual([r for _, _, r in first + second], [0.975, 1.0, -12.0])
        self.assertEqual(list(advantages([], 100, PPO)), [])

    def test_population_normalization_and_constant_advantages(self):
        epsilon = PPO["normalizationEpsilon"]
        for values in ([0.1], [0.1] * 3, [-12.0] * 256):
            a = torch.tensor(values, dtype=torch.float64)
            self.assertTrue(torch.equal(normalize_advantages(a, epsilon), torch.zeros_like(a)))
        a = torch.tensor([-1.0, 3.0], dtype=torch.float64)
        expected = torch.tensor([-2.0, 2.0], dtype=torch.float64) / (2 + 1e-8)
        self.assertTrue(torch.equal(normalize_advantages(a, epsilon), expected))

    def test_clipping_limits_only_the_favorable_direction(self):
        ratios = torch.tensor([1.5, 0.5, 0.5, 1.5, 1.0], dtype=torch.float64, requires_grad=True)
        a = torch.tensor([2.0, -2.0, 2.0, -2.0, 2.0], dtype=torch.float64)
        terms, fraction = clipped_surrogate(ratios, a, PPO["epsilon"])
        expected = torch.tensor([2.4, -1.6, 1.0, -3.0, 2.0], dtype=torch.float64)
        torch.testing.assert_close(terms, expected, rtol=0, atol=1e-6)
        self.assertEqual(fraction.item(), 0.8)
        terms.sum().backward()
        self.assertEqual(ratios.grad.tolist(), [0.0, 0.0, 2.0, -2.0, 2.0])


class UpdateTest(unittest.TestCase):
    def setUp(self):
        self.network = make_network(42, "cpu")
        with torch.no_grad():
            for parameter in self.network.parameters():
                parameter.zero_()
        self.optimizer = torch.optim.Adam(self.network.parameters(), lr=PPO["learningRate"])
        self.shuffle = torch.Generator().manual_seed(7)
        self.row = {"x": positions()[-1].tolist(), "mask": [True, False, True, False, False, False, False, False],
                    "index": 0, "value": 0.0, "logProb": -math.log(2)}

    def test_one_adam_step_favors_the_positive_action_with_zero_value_error(self):
        x = torch.tensor([self.row["x"]] * 2, dtype=torch.float32)
        mask = torch.tensor([self.row["mask"]] * 2)
        old = torch.full((2,), -math.log(2), dtype=torch.float64)
        targets = torch.zeros(2, dtype=torch.float64)
        a = torch.tensor([1.0, -1.0], dtype=torch.float64)
        before = tensor_sha(self.network)
        metrics = _step(self.network, self.optimizer, PPO, x, mask, torch.tensor([0, 2]), old, targets, a)
        self.assertEqual(metrics["valueLoss"], 0.0)
        self.assertAlmostEqual(metrics["entropy"], math.log(2))
        self.assertAlmostEqual(metrics["loss"], -0.01 * math.log(2))
        self.assertGreater(metrics["gradNorm"], 0.5)
        self.assertLessEqual(self.network.policy.bias.grad.norm().item(), 0.5)
        self.assertNotEqual(before, tensor_sha(self.network))
        logp, values, _ = masked_policy(self.network, x, mask)
        self.assertGreater(logp[0, 0].exp().item(), 0.5)
        self.assertLess(logp[0, 2].exp().item(), 0.5)
        self.assertEqual(values.tolist(), [0.0, 0.0])

    def test_reject_all_stale_predictions_before_any_step_or_shuffle(self):
        before = tensor_sha(self.network)
        order = self.shuffle.get_state()
        for bad in ({"value": 0.01}, {"logProb": -0.7}, {"logProb": math.nan}, {"index": 1}):
            samples = [([self.row], 1.0)] * 256 + [([{**self.row, **bad}], -1.0)]
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                update(self.network, self.optimizer, self.shuffle, samples, PPO)
        with self.assertRaisesRegex(ValueError, "No trainable decisions"):
            update(self.network, self.optimizer, self.shuffle, [], PPO)
        self.assertEqual(tensor_sha(self.network), before)
        self.assertEqual(len(self.optimizer.state), 0)
        self.assertTrue(torch.equal(self.shuffle.get_state(), order))

    def test_each_epoch_shuffles_and_trains_the_short_final_batch(self):
        samples = [([{**self.row, "index": 2 * (i % 2)}], (-1.0)**i) for i in range(257)]
        digest = hashlib.sha256()
        generator = torch.Generator().manual_seed(7)
        for _ in range(4):
            digest.update(torch.randperm(257, generator=generator).numpy().tobytes())
        sizes = []
        self.network.register_forward_pre_hook(lambda module, args: sizes.append(len(args[0])))
        metrics = update(self.network, self.optimizer, self.shuffle, samples, PPO)
        self.assertEqual(sizes, [257] + [256, 1] * 4)
        self.assertEqual(self.optimizer.state[self.network.policy.bias]["step"].item(), 8)
        self.assertEqual(metrics["sampleOrderSha256"], digest.hexdigest())
        self.assertEqual(metrics["decisions"], 257)
        self.assertAlmostEqual(metrics["loss"], metrics["policyLoss"] + 0.5 * metrics["valueLoss"]
                               - 0.01 * metrics["entropy"])

    def test_non_finite_loss_gradient_or_parameter_aborts(self):
        with self.assertRaisesRegex(ValueError, "loss"):
            update(self.network, self.optimizer, self.shuffle, [([self.row], 1e200)], PPO)
        samples = [([self.row], 1.0), ([{**self.row, "index": 2}], -1.0)]
        with self.network.policy.bias.register_hook(lambda grad: grad * math.nan):
            with self.assertRaisesRegex(RuntimeError, "non-finite"):
                update(self.network, self.optimizer, self.shuffle, samples, PPO)
        self.assertEqual(len(self.optimizer.state), 0)

        @torch.no_grad()
        def ruin_weight(*args):
            self.network.policy.bias[1] = math.inf

        with self.optimizer.register_step_post_hook(ruin_weight):
            with self.assertRaisesRegex(ValueError, "parameter"):
                update(self.network, self.optimizer, self.shuffle, samples, PPO)
