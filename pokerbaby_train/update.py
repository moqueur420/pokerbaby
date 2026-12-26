"""One on-policy update for the P1 smoke experiment."""

import hashlib
import math

import torch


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


def _predict(network, x, mask, index):
    logits, value = network(x)
    allowed = logits.double().masked_fill(~mask, -torch.inf)
    logp = allowed.log_softmax(dim=1)
    entropy = -(logp.exp() * logp.masked_fill(~mask, 0)).sum(dim=1)
    return logp.gather(1, index[:, None]).flatten(), value.flatten().double(), entropy


def update(network, optimizer, shuffle, trajectories, ppo):
    data = [item for steps, reward in trajectories for item in advantages(steps, reward, ppo)]
    if not data:
        raise ValueError("No trainable decisions")
    rows, adv, target = zip(*data, strict=True)
    device = next(network.parameters()).device
    x = torch.tensor([row["x"] for row in rows], dtype=torch.float32, device=device)
    mask = torch.tensor([row["mask"] for row in rows], dtype=torch.bool, device=device)
    index = torch.tensor([row["index"] for row in rows], dtype=torch.long, device=device)
    old = torch.tensor([r["logProb"] for r in rows], dtype=torch.float64, device=device)
    values = torch.tensor([r["value"] for r in rows], dtype=torch.float64, device=device)
    targets = torch.tensor(target, dtype=torch.float64, device=device)
    a = torch.tensor(adv, dtype=torch.float64, device=device)
    a = (a - a.mean()) / (a.std(correction=0) + ppo["normalizationEpsilon"])
    with torch.no_grad():
        prob, predicted, _ = _predict(network, x, mask, index)
        if not (torch.allclose(prob, old, rtol=1e-5, atol=1e-5)
                and torch.allclose(predicted, values, rtol=1e-5, atol=1e-5)):
            raise ValueError("Java and PyTorch differ on the frozen policy")

    order_sha = hashlib.sha256()
    total_loss = 0.0
    for _ in range(ppo["epochs"]):
        order = torch.randperm(len(rows), generator=shuffle)
        order_sha.update(order.numpy().tobytes())
        for batch in order.split(ppo["miniBatchSize"]):
            batch = batch.to(device)
            prob, predicted, entropy = _predict(network, x[batch], mask[batch], index[batch])
            ratio = (prob - old[batch]).exp()
            clipped = ratio.clamp(1 - ppo["epsilon"], 1 + ppo["epsilon"])
            policy_loss = -torch.minimum(ratio * a[batch], clipped * a[batch]).mean()
            value_loss = (predicted - targets[batch]).square().mean()
            loss = policy_loss + ppo["valueCoefficient"] * value_loss - ppo["entropyCoefficient"] * entropy.mean()
            if not math.isfinite(loss.item()):
                raise ValueError("Non-finite training loss")
            optimizer.zero_grad(set_to_none=True)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(network.parameters(), ppo["maxGradNorm"], error_if_nonfinite=True)
            optimizer.step()
            total_loss += loss.item() * len(batch)
    if not all(torch.isfinite(p).all() for p in network.parameters()):
        raise ValueError("Non-finite parameter after update")
    return {"decisions": len(rows), "sampleOrderSha256": order_sha.hexdigest(),
            "loss": total_loss / (len(rows) * ppo["epochs"])}
