"""РД-02–05. Scalar card enumeration is independent of the exported encoder."""

import itertools
import math
from pathlib import Path
import tempfile
import unittest

import torch

from pokerbaby_train.experience import _check_cards
from pokerbaby_train.policy import checked_forward, export, make_network, positions
from pokerbaby_train.ranges import Observations, class_index, label
from pokerbaby_train.runtime import ROOT, file_sha, run_java

RANKS = "23456789TJQKA"
SUITS = "cdhs"


def position(hole, board=""):
    x = positions()[0].clone()
    x[:108] = 0
    x[104 + {0: 0, 3: 1, 4: 2, 5: 3}[len(board.split())]] = 1
    for start, cards in ((0, hole), (52, board)):
        for rank, suit in cards.split():
            x[start + 4 * RANKS.index(rank) + SUITS.index(suit)] = 1
    return x


def permute(x, suits):
    out = x.clone()
    out[:, :104] = x[:, :104].reshape(-1, 26, 4)[:, :, suits].flatten(1)
    return out


class RangeEncodingTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        torch.set_num_threads(1)
        cls.network = make_network(42, "cpu", "range169-v1")

    def test_external_contract_and_separate_architectures(self):
        old = make_network(42, "cpu")
        self.assertEqual(128, old.body[0].in_features)
        self.assertEqual(297, self.network.body[0].in_features)
        self.assertEqual(144393, sum(p.numel() for p in self.network.parameters()))
        self.assertEqual([torch.Size((8, 8)), torch.Size((8, 1))],
                         [y.shape for y in checked_forward(self.network, positions())])
        with self.assertRaisesRegex(ValueError, "policyProfile"):
            make_network(42, "cpu", "range169-v2")

    def test_every_combination_and_suit_permutation(self):
        pairs = list(itertools.combinations(range(52), 2))
        x = positions()[:1].repeat(len(pairs), 1)
        x[:, :52] = 0
        x.scatter_(1, torch.tensor(pairs), 1)
        expected = torch.zeros(len(pairs), 169)
        for k, (a, b) in enumerate(pairs):
            low, high = 12 - a // 4, 12 - b // 4
            i, j = (high, low) if a % 4 == b % 4 else (low, high)
            expected[k, 13 * i + j] = 1
        z = self.network.encode(x)
        self.assertEqual((1326, 297), tuple(z.shape))
        self.assertTrue(torch.equal(expected, z[:, :169]))
        self.assertTrue(torch.equal(z[:, 273:], x[:, 104:]))
        self.assertEqual(169, z.unique(dim=0).size(0))
        for i, (a, b) in enumerate(pairs):
            self.assertEqual(int(expected[i].argmax()), class_index(b, a))
        for index, name in ((0, "AA"), (14, "KK"), (168, "22"), (1, "AKs"),
                            (99, "76s"), (13, "AKo"), (163, "72o")):
            self.assertEqual(name, label(index))
        counts = torch.bincount(expected.sum(0).long(), minlength=13)
        self.assertEqual([13, 78, 78], counts[[6, 4, 12]].tolist())
        fixtures = positions()
        mixed = self.network.encode(fixtures)
        for suits in itertools.permutations(range(4)):
            self.assertTrue(torch.equal(z, self.network.encode(permute(x, suits))))
            self.assertTrue(torch.equal(mixed, self.network.encode(permute(fixtures, suits))))

    def test_cards_on_board_stay_linked_to_hole_suits(self):
        rows = [position("As Ks", board) for board in
                ("Qs 7s 2d", "Qh 7h 2d", "Ac Kd 2h", "Qs Js 2d", "9c 5d 2h")]
        rows.extend([position("Kh Ah", "Qh 7h 2d"), position("Ks As", "Qs 7s 2d")])
        z = self.network.encode(torch.stack(rows))
        self.assertTrue((z[:, 1] == 1).all())
        self.assertTrue(torch.equal(z[0], z[-1]) and torch.equal(z[0], z[-2]))
        self.assertEqual(5, z.unique(dim=0).size(0))

    def test_invalid_card_planes_and_street(self):
        x = position("As Kc", "Qh 7h 2d")
        for index, value in ((51, 0), (1, 1), (52 + 51, 1), (52 + 1, 0),
                             (104, 1), (105, 0), (5, 0.1), (52, float("nan"))):
            bad = x.clone()
            bad[index] = value
            with self.subTest(index=index), self.assertRaises(ValueError):
                checked_forward(self.network, bad[None])

    def test_validate_visible_cards_before_ppo(self):
        x = position("As Kc", "Qh 7h 2d").tolist()
        view = {"street": "FLOP", "holeCards": ["Kc", "As"], "board": ["Qh", "7h", "2d"]}
        _check_cards(view, x)
        for changes in ({"street": "TURN"}, {"holeCards": ["As", "As"]}, {"holeCards": ["As", "Kd"]},
                        {"board": ["Qh", "As", "2d"]}, {"board": ["Qh", "7s", "2d"]}):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                _check_cards({**view, **changes}, x)

    def test_observed_frequencies_count_players_once_and_exclude_blinds(self):
        stats = Observations(0, 100)
        for bot in ("calling-v1", "random-v1", "tight-v1", "aggressive-v1", "heuristic-v1"):
            for seat in (0, 1):
                if seat == 0 or bot != "calling-v1":
                    view = {"street": "PREFLOP", "holeCards": ["As", "Ks"], "streetBets": [100, 100]}
                    row = {"player": "A", "decisionIndex": seat, "observation": view}
                    stats.decision({**row, "action": {"type": "CALL" if seat == 0 else "CHECK"},
                                    "model": {"index": 2 if seat == 0 else 1}})
                    if not seat:
                        for decision in (2, 4):
                            stats.decision({**row, "decisionIndex": decision, "action": {"type": "RAISE"}})
                stats.end({"seatA": seat, "netA": 10 - 20 * seat}, bot)
        btn, bb = stats.summary().values()
        self.assertEqual((5, 5, 5), (btn["preflopHands"], btn["vpipHands"], btn["pfrHands"]))
        self.assertEqual((4, 0, 0), (bb["preflopHands"], bb["vpipHands"], bb["pfrHands"]))
        self.assertEqual(5, stats.counts["BTN_FIRST"][1][2])
        self.assertEqual(4, stats.counts["BB_VS_LIMP"][1][1])
        self.assertEqual(-10, bb["bbPer100ByBot"]["tight-v1"])

    def test_gradient_reaches_active_class_and_no_other_class(self):
        net = make_network(42, "cpu", "range169-v1")
        logits, value = net(position("As Ks")[None])
        (logits.sum() + value.sum()).backward()
        norms = net.body[0].weight.grad[:, :169].abs().sum(dim=0)
        self.assertEqual([1], norms.nonzero().flatten().tolist())

    @torch.no_grad()
    def test_linear_sums_survive_cancellation_in_single_and_batched_inference(self):
        net = make_network(42, "cpu", "range169-v1")
        for layer in (net.body[0], net.body[2], net.policy, net.value):
            self.assertEqual(torch.float32, layer.weight.dtype)
            layer.weight.zero_()
            layer.weight[:, :3] = torch.tensor([2**25, 0.125, -(2**25)])
            layer.bias.fill_(0.25)
            for n in (1, 8, 256):
                result = layer(torch.ones(n, layer.in_features))
                self.assertEqual(torch.float32, result.dtype)
                self.assertTrue((result == 0.375).all())

    @torch.no_grad()
    def test_java_plays_the_exported_class_and_position_policy(self):
        net = make_network(42, "cpu", "range169-v1")
        for param in net.parameters():
            param.zero_()
        # Unit 0: AKs on button, 1: 72o, 2: AKs in BB. No connection
        # from either card plane can affect the decision in this fixture.
        first = net.body[0]
        first.weight[0, 1] = first.weight[2, 1] = 1
        first.weight[1, 163] = 1
        first.weight[0, 273 + 4] = 1
        first.bias[0] = -1
        first.weight[2, 273 + 4] = -1
        net.body[2].weight[:3, :3] = torch.eye(3)
        net.body[2].bias[3:6] = 1
        net.value.weight[0, 3:6] = torch.tensor([2**25, 0.125, -(2**25)])
        net.policy.weight[:, :3] = -60
        for column, actions in enumerate(({2: .3, 3: .7}, {0: .9, 2: .1}, {2: .8, 3: .2})):
            for index, probability in actions.items():
                net.policy.weight[index, column] = math.log(probability)
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp)
            export(net, path)
            graph = path / "model.onnx"
            check = run_java(str(ROOT / "tests/p1/RangeChoices.java"), str(graph), file_sha(graph), timeout=120)
            self.assertEqual(0, check.returncode, check.stderr)
