"""The fixed network shared by the device probe and the short training run."""

import csv
import hashlib
import json
from pathlib import Path

import torch
from torch import nn

OPSET = 18


class ActorCritic(nn.Module):
    def __init__(self):
        super().__init__()
        self.body = nn.Sequential(nn.Linear(128, 256), nn.ReLU(), nn.Linear(256, 256), nn.ReLU())
        self.policy = nn.Linear(256, 8)
        self.value = nn.Linear(256, 1)

    def forward(self, x):
        hidden = self.body(x)
        return self.policy(hidden), self.value(hidden)


def make_network(seed, device):
    # nn.Linear initializes using the CPU generator. Fork and restore it so neither
    # a diagnostic run nor an export changes the independent sample order.
    with torch.random.fork_rng(devices=[]):
        torch.random.default_generator.manual_seed(int(seed))
        return ActorCritic().to(device)


def positions():
    path = Path(__file__).resolve().parents[1] / "examples/p1/positions.tsv"
    with path.open(encoding="utf-8", newline="") as source:
        rows = [list(map(float, row["x"].split(","))) for row in csv.DictReader(source, delimiter="\t")]
    tensor = torch.tensor(rows, dtype=torch.float32)
    if tensor.shape != (8, 128) or not ((tensor >= 0) & (tensor <= 1)).all():
        raise ValueError("Invalid reference positions")
    return tensor


def tensor_sha(network):
    digest = hashlib.sha256()
    for name, tensor in network.state_dict().items():
        digest.update(name.encode())
        digest.update(tensor.detach().cpu().contiguous().numpy().tobytes())
    return digest.hexdigest()


def export(network, directory):
    import onnx

    frozen = make_network(0, "cpu")
    frozen.load_state_dict(network.state_dict())
    frozen.eval()
    x = positions()
    with torch.no_grad():
        logits, values = frozen(x)
    probes = [{"x": row.tolist(), "logits": scores.tolist(), "value": v.item()}
              for row, scores, v in zip(x, logits, values, strict=True)]
    (directory / "probes.json").write_text(json.dumps(probes, allow_nan=False), encoding="utf-8")
    graph = directory / "model.onnx"
    torch.onnx.export(frozen, (x,), graph, input_names=["x"], output_names=["logits", "value"],
                      dynamo=True, dynamic_shapes={"x": {0: torch.export.Dim("N")}},
                      opset_version=OPSET, external_data=False, verbose=False)
    onnx.checker.check_model(str(graph))
