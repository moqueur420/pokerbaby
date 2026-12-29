"""P1.4. The eight action scores are masked outside the network and ONNX graph."""

import csv
import math
import unittest

import torch

from pokerbaby_train.policy import make_network, masked_policy, positions
from pokerbaby_train.runtime import ROOT
from pokerbaby_train.update import _predict


class PolicyTest(unittest.TestCase):
    @torch.no_grad()
    def test_single_permuted_and_batched_reference_positions(self):
        x = positions()
        with (ROOT / "examples/p1/positions.tsv").open(encoding="utf-8") as source:
            mask = torch.tensor([[bit == "1" for bit in row["mask"]]
                                 for row in csv.DictReader(source, delimiter="\t")])
        network = make_network(42, "cpu").eval()
        order = [4, 0, 7, 1, 3, 5, 2, 6]
        batch = network(x)
        permuted = network(x[order])
        singles = [network(row[None]) for row in x]
        for i, width in enumerate((8, 1)):
            self.assertEqual(batch[i].shape, (8, width))
            self.assertEqual(batch[i].dtype, torch.float32)
            torch.testing.assert_close(batch[i][order], permuted[i], atol=1e-5, rtol=1e-5)
            torch.testing.assert_close(batch[i], torch.cat([s[i] for s in singles]), atol=1e-5, rtol=1e-5)

        # A separate scalar oracle for the JVM's max-subtracted double weights.
        logp, values, entropy = masked_policy(network, x, mask)
        probabilities = logp.exp()
        self.assertTrue((probabilities[~mask] == 0).all())
        self.assertTrue(((probabilities.sum(dim=1) - 1).abs() <= 1e-6).all())
        self.assertTrue(torch.equal(values, batch[1][:, 0].double()))
        for i, (scores, enabled) in enumerate(zip(batch[0].tolist(), mask.tolist(), strict=True)):
            ceiling = max(v for v, legal in zip(scores, enabled) if legal)
            weights = [math.exp(v - ceiling) if legal else 0 for v, legal in zip(scores, enabled)]
            expected = [w / sum(weights) for w in weights]
            for actual, p in zip(probabilities[i].tolist(), expected, strict=True):
                self.assertAlmostEqual(actual, p, places=14)
            self.assertAlmostEqual(entropy[i].item(), -sum(p * math.log(p) for p in expected if p), places=14)

    def test_two_equal_choices_and_one_forced_choice(self):
        x = positions()[:2]
        mask = torch.tensor([[True, False, True, False, False, False, False, False],
                             [False, False, True, False, False, False, False, False]])
        logits = torch.full((2, 8), torch.finfo(torch.float32).max)
        logits[:, (0, 2)] = -1000
        logits.requires_grad_()
        for index in (0, 2):
            logp, values, entropy = _predict(lambda _: (logits, torch.tensor([[0.5], [-1.25]])),
                                             x, mask, torch.tensor([index, 2]))
            self.assertEqual(logp.dtype, torch.float64)
            self.assertEqual(entropy.dtype, torch.float64)
            self.assertAlmostEqual(logp[0].item(), -math.log(2))
            self.assertAlmostEqual(entropy[0].item(), math.log(2))
            self.assertEqual(logp[1].item(), 0)
            self.assertEqual(entropy[1].item(), 0)
            self.assertEqual(values.tolist(), [0.5, -1.25])
        (logp + entropy).sum().backward()
        self.assertTrue(torch.isfinite(logits.grad).all())
        self.assertTrue((logits.grad[~mask] == 0).all())

    def test_non_finite_scores_are_rejected_even_when_masked(self):
        x = positions()[:1]
        mask = torch.tensor([[True, False, True, False, False, False, False, False]])
        for bad in (math.nan, math.inf, -math.inf):
            for field in ("input", "legal", "forbidden", "value"):
                with self.subTest(bad=bad, field=field):
                    inputs = x.clone()
                    logits, value = torch.zeros(1, 8), torch.zeros(1, 1)
                    if field == "input":
                        inputs[0, 7] = bad
                    elif field == "value":
                        value[0, 0] = bad
                    else:
                        logits[0, int(field == "forbidden")] = bad
                    with self.assertRaises(ValueError):
                        _predict(lambda _: (logits, value), inputs, mask, torch.tensor([0]))

    def test_no_broadcasting_or_flattening_of_invalid_tensors(self):
        x = positions()[:2]
        logits, values = torch.zeros(2, 8), torch.zeros(2, 1)
        mask = torch.ones(2, 8, dtype=torch.bool)
        index = torch.tensor([0, 2])
        for args in ((x[:, :-1], logits, values, mask, index),
                     (x.double(), logits, values, mask, index),
                     (x, logits[:1], values, mask, index),
                     (x, logits[:, :7], values, mask, index),
                     (x, logits.double(), values, mask, index),
                     (x, logits, values.flatten(), mask, index),
                     (x, logits, values[:1], mask, index),
                     (x, logits, values.double(), mask, index),
                     (x, logits, values, mask[:1], index),
                     (x, logits, values, ~mask, index),
                     (x, logits, values, mask, index[:1]),
                     (x, logits, values, mask, torch.tensor([0, 8]))):
            inputs, scores, estimates, enabled, selected = args
            with self.subTest(shapes=[t.shape for t in args]), self.assertRaises(ValueError):
                _predict(lambda _: (scores, estimates), inputs, enabled, selected)
        mask[1, 2] = False
        with self.assertRaises(ValueError):
            _predict(lambda _: (logits, values), x, mask, index)
