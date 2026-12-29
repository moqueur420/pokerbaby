"""An explicit starting-hand class and a joint canonical order for all visible suits."""

import torch
from torch import nn


def validate_cards(x):
    """Reject malformed observations outside the exported, purely numerical graph."""
    cards, street = x[:, :104], x[:, 104:108]
    hole, board = cards[:, :52], cards[:, 52:]
    expected = 3 * street[:, 1] + 4 * street[:, 2] + 5 * street[:, 3]
    if not (((cards == 0) | (cards == 1)).all() and (hole.sum(1) == 2).all()
            and ((hole * board) == 0).all() and ((street == 0) | (street == 1)).all()
            and (street.sum(1) == 1).all() and (board.sum(1) == expected).all()):
        raise ValueError("Invalid card planes or street in hu-features-v1")


def _exchange(left, right):
    # Two independent 13-bit integer keys fit exactly in float32. Tied columns
    # are identical, including their board cards, so no suit ID breaks a tie.
    swap = (left[:, :1] < right[:, :1]) | (
        (left[:, :1] == right[:, :1]) & (left[:, 1:2] < right[:, 1:2]))
    return torch.where(swap, right, left), torch.where(swap, left, right)


class RangeEncoder(nn.Module):
    """Map x[N,128] to [169 classes, 52 hole, 52 board, 24 context] inside ONNX."""

    def __init__(self):
        super().__init__()
        self.register_buffer("powers", (2.0 ** torch.arange(13)).view(1, 13, 1))
        self.register_buffer("pairs", torch.eye(13))
        self.register_buffer("suited", torch.ones(13, 13).triu(diagonal=1))

    def forward(self, x):
        hole = x[:, :52].reshape(-1, 13, 4)
        board = x[:, 52:104].reshape(-1, 13, 4)

        # The chart runs A..2, opposite to the two card planes. A dot
        # product counts suited combinations for each pair of distinct ranks.
        ranks = hole.flip(1)
        counts = ranks.sum(2, keepdim=True)
        same = ranks @ ranks.transpose(1, 2)
        different = counts @ counts.transpose(1, 2) - same
        classes = ((counts - 1).relu() * self.pairs + same * self.suited
                   + different * self.suited.T)

        hole_key = (hole * self.powers).sum(1, keepdim=True)
        board_key = (board * self.powers).sum(1, keepdim=True)
        # Sort the four JOINT columns; sorting the two planes independently
        # would erase the distinction between matching and nonmatching suits.
        a, b, c, d = torch.cat((hole_key, board_key, hole, board), dim=1).unbind(2)
        a, b = _exchange(a, b)
        c, d = _exchange(c, d)
        a, c = _exchange(a, c)
        b, d = _exchange(b, d)
        b, c = _exchange(b, c)
        canonical = torch.stack((a, b, c, d), dim=2)[:, 2:]
        return torch.cat((classes.flatten(1), canonical.flatten(1), x[:, 104:]), dim=1)
