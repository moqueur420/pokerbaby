"""P1 actor-critic and the masked distribution used outside the exported graph."""

import csv
import hashlib
import json
from pathlib import Path

import torch
from torch import nn

from .encoding import RangeEncoder, validate_cards
from .plan import BASELINE, ENCODING, RANGE169

OPSET = 18


class RangeLinear(nn.Linear):
    """Keep float32 parameters and layer boundaries, accumulate the dot product in float64.

    Near-cancelling sums can otherwise exceed the parity tolerance when the
    same row is evaluated alone by ORT and in a training batch by PyTorch.
    """

    def forward(self, x):
        return nn.functional.linear(x.double(), self.weight.double(), self.bias.double()).float()


class ActorCritic(nn.Module):
    def __init__(self, profile=BASELINE):
        super().__init__()
        if profile not in (BASELINE, RANGE169):
            raise ValueError(f"Unknown policyProfile: {profile}")
        self.profile = profile
        self.encode = RangeEncoder() if profile == RANGE169 else nn.Identity()
        width = ENCODING["internalWidth"] if profile == RANGE169 else 128
        linear = RangeLinear if profile == RANGE169 else nn.Linear
        self.body = nn.Sequential(linear(width, 256), nn.ReLU(), linear(256, 256), nn.ReLU())
        self.policy = linear(256, 8)
        self.value = linear(256, 1)

    def forward(self, x):
        hidden = self.body(self.encode(x))
        return self.policy(hidden), self.value(hidden)


def make_network(seed, device, profile=BASELINE):
    # nn.Linear initializes using the CPU generator. Fork and restore it so neither
    # a diagnostic run nor an export changes the independent sample order.
    with torch.random.fork_rng(devices=[]):
        torch.random.default_generator.manual_seed(int(seed))
        return ActorCritic(profile).to(device)


def checked_forward(network, x):
    """Validate the full ONNX contract before a mask can hide a non-finite score."""
    if x.ndim != 2 or x.shape[1] != 128 or x.shape[0] == 0 or x.dtype != torch.float32:
        raise ValueError("Expected float32 x[N,128] with N > 0")
    if getattr(network, "profile", None) == RANGE169:
        validate_cards(x)
    logits, value = network(x)
    if logits.shape != (len(x), 8) or logits.dtype != torch.float32:
        raise ValueError("Expected float32 logits[N,8]")
    if value.shape != (len(x), 1) or value.dtype != torch.float32:
        raise ValueError("Expected float32 value[N,1]")
    if not (torch.isfinite(x).all() & torch.isfinite(logits).all() & torch.isfinite(value).all()):
        raise ValueError("Non-finite network input, logits or value")
    return logits, value


def masked_policy(network, x, mask):
    """Return log probabilities, BB estimates and entropy for each decision."""
    logits, value = checked_forward(network, x)
    if mask.dtype != torch.bool or mask.shape != logits.shape or not mask.any(dim=1).all():
        raise ValueError("Expected a nonempty boolean action mask per position")
    # log_softmax subtracts the maximum over legal scores in float64. Do not
    # multiply zero by -inf, even in a branch whose gradient will be ignored.
    logp = logits.double().masked_fill(~mask, -torch.inf).log_softmax(dim=1)
    probabilities = logp.exp()
    entropy = -(probabilities * logp.masked_fill(probabilities == 0, 0)).sum(dim=1)
    return logp, value[:, 0].double(), entropy


def _references():
    path = Path(__file__).resolve().parents[1] / "examples/p1/positions.tsv"
    with path.open(encoding="utf-8", newline="") as source:
        return list(csv.DictReader(source, delimiter="\t"))


def positions():
    rows = [list(map(float, row["x"].split(","))) for row in _references()]
    tensor = torch.tensor(rows, dtype=torch.float32)
    if tensor.shape != (8, 128) or not ((tensor >= 0) & (tensor <= 1)).all():
        raise ValueError("Invalid reference positions")
    return tensor


def _probes(frozen):
    # Rotate suits in the two 52-bit card planes. Java independently deals the
    # corresponding ordered decks and replays the actions in the engine.
    base = positions()
    cards = base[:, :104].reshape(8, 26, 4)
    x = torch.cat([torch.cat((cards.roll(i, 2).flatten(1), base[:, 104:]), 1) for i in range(4)])
    rows = _references() * 4
    masks = torch.tensor([[bit == "1" for bit in row["mask"]] for row in rows])
    with torch.no_grad():
        logits, values = checked_forward(frozen, x)
        logp, _, _ = masked_policy(frozen, x, masks)
    probes = []
    for i, row in enumerate(rows):
        probabilities = logp[i].exp()
        u = ((i * 13) % len(rows) + 0.5) / len(rows)
        index = int((probabilities.cumsum(0) <= u).sum())
        probes.append({"x": x[i].tolist(), "logits": logits[i].tolist(), "value": values[i].item(),
                       "mask": masks[i].tolist(), "actions": row["actions"].split(","),
                       "probabilities": probabilities.tolist(), "u": u, "index": index,
                       "logProb": logp[i, index].item()})
    return probes


def tensor_sha(network):
    digest = hashlib.sha256()
    for name, tensor in network.state_dict().items():
        digest.update(name.encode())
        digest.update(tensor.detach().cpu().contiguous().numpy().tobytes())
    return digest.hexdigest()


def export(network, directory):
    import onnx
    from .runtime import writable_directory

    directory = writable_directory(directory)
    graph = directory / "model.onnx"
    probes_file = directory / "probes.json"
    if any(p.exists() or p.is_symlink() for p in (graph, probes_file)):
        raise ValueError(f"{directory}: refusing to overwrite an existing graph or probes")
    frozen = make_network(0, "cpu", network.profile)
    frozen.load_state_dict(network.state_dict())
    frozen.eval()
    x = positions()
    probes = _probes(frozen)
    probes_file.write_text(json.dumps(probes, allow_nan=False), encoding="utf-8")
    torch.onnx.export(frozen, (x,), graph, input_names=["x"], output_names=["logits", "value"],
                      dynamo=True, dynamic_shapes={"x": {0: torch.export.Dim("N")}},
                      opset_version=OPSET, external_data=False, verbose=False)
    onnx.checker.check_model(str(graph))
