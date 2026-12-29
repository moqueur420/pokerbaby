"""One PPO-Clip update on the completed hands of a single frozen generation."""

import hashlib
import math

import torch

from .plan import RANGE169
from .policy import masked_policy


def advantages(steps, reward, ppo):
    """Last decision receives the whole player's settlement. Never carry GAE across hands."""
    advantage = next_value = 0.0
    result = []
    for step in reversed(steps):
        value = step["value"]
        delta = reward + ppo["gamma"] * next_value - value
        advantage = delta + ppo["gamma"] * ppo["lambda"] * advantage
        result.append((step, advantage, advantage + value))
        next_value, reward = value, 0.0
    return reversed(result)


def normalize_advantages(a, epsilon):
    # Even the mean of three identical 0.1s can differ from 0.1 in float64.
    if a.amin() == a.amax():
        return torch.zeros_like(a)
    return (a - a.mean()) / (a.std(correction=0) + epsilon)


def clipped_surrogate(ratio, advantage, epsilon):
    """Return one PPO objective per decision and the fraction of ratios outside the clip interval."""
    clipped = ratio.clamp(1 - epsilon, 1 + epsilon)
    return torch.minimum(ratio * advantage, clipped * advantage), (ratio != clipped).double().mean()


def _predict(network, x, mask, index):
    logp, value, entropy = masked_policy(network, x, mask)
    if (index.shape != (len(x),) or index.dtype != torch.long
            or not ((index >= 0) & (index < logp.shape[1])).all()):
        raise ValueError("Expected one action index in [0,7] per position")
    selected = logp.gather(1, index[:, None])[:, 0]
    if not torch.isfinite(selected).all():
        raise ValueError("Selected action is masked")
    return selected, value, entropy


def _step(network, optimizer, ppo, x, mask, index, old_logp, targets, advantage):
    logp, predicted, entropy = _predict(network, x, mask, index)
    ratio = (logp - old_logp).exp()
    surrogate, clip_fraction = clipped_surrogate(ratio, advantage, ppo["epsilon"])
    policy_loss = -surrogate.mean()
    value_loss = (predicted - targets).square().mean()
    entropy = entropy.mean()
    loss = policy_loss + ppo["valueCoefficient"] * value_loss - ppo["entropyCoefficient"] * entropy
    scalar_loss = loss.item()
    if not math.isfinite(scalar_loss):
        raise ValueError("Non-finite training loss")
    optimizer.zero_grad(set_to_none=True)
    loss.backward()
    norm = torch.nn.utils.clip_grad_norm_(network.parameters(), ppo["maxGradNorm"], error_if_nonfinite=True)
    optimizer.step()
    if not torch.stack([torch.isfinite(p).all() for p in network.parameters()]).all():
        raise ValueError("Non-finite parameter after optimizer step")
    return {"loss": scalar_loss, "policyLoss": policy_loss.item(), "valueLoss": value_loss.item(),
            "entropy": entropy.item(), "clipFraction": clip_fraction.item(), "gradNorm": norm.item()}


def update(network, optimizer, shuffle, trajectories, ppo):
    data = [item for steps, reward in trajectories for item in advantages(steps, reward, ppo)]
    if not data:
        raise ValueError("No trainable decisions")
    rows, adv, target = zip(*data, strict=True)
    device = next(network.parameters()).device
    x = torch.tensor([row["x"] for row in rows], dtype=torch.float32, device=device)
    mask = torch.tensor([row["mask"] for row in rows], dtype=torch.bool, device=device)
    index = torch.tensor([row["index"] for row in rows], dtype=torch.long, device=device)
    old_logp = torch.tensor([r["logProb"] for r in rows], dtype=torch.float64, device=device)
    values = torch.tensor([r["value"] for r in rows], dtype=torch.float64, device=device)
    targets = torch.tensor(target, dtype=torch.float64, device=device)
    a = torch.tensor(adv, dtype=torch.float64, device=device)
    # Validate the entire iteration before drawing the first permutation or changing any weights.
    with torch.no_grad():
        logp, predicted, _ = _predict(network, x, mask, index)
        if not (old_logp.shape == logp.shape and (old_logp <= 0).all()
                and torch.allclose(logp, old_logp, rtol=1e-5, atol=1e-5)
                and torch.allclose(predicted, values, rtol=1e-5, atol=1e-5)):
            raise ValueError("Java and PyTorch differ on the frozen policy")
        if not (torch.isfinite(targets).all() & torch.isfinite(a).all()):
            raise ValueError("Non-finite GAE target or advantage")
        a = normalize_advantages(a, ppo["normalizationEpsilon"])

    order_sha = hashlib.sha256()
    totals = {}
    for _ in range(ppo["epochs"]):
        order = torch.randperm(len(rows), generator=shuffle)
        order_sha.update(order.numpy().tobytes())
        for batch in order.split(ppo["miniBatchSize"]):
            batch = batch.to(device)
            metrics = _step(network, optimizer, ppo, x[batch], mask[batch], index[batch],
                            old_logp[batch], targets[batch], a[batch])
            for name, value in metrics.items():
                totals[name] = totals.get(name, 0.0) + value * len(batch)
    means = {name: total / (len(rows) * ppo["epochs"]) for name, total in totals.items()}
    if getattr(network, "profile", None) == RANGE169:
        # Both predictions above are from the frozen policy, before the first update.
        means["maxOldLogProbError"] = (logp - old_logp).abs().max().item()
        means["maxOldValueError"] = (predicted - values).abs().max().item()
    return {"decisions": len(rows), "sampleOrderSha256": order_sha.hexdigest(), **means}
