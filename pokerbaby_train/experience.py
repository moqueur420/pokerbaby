"""Read the committed PB1 prefix. No poker rules or reconstruction of missing evaluations."""

import hashlib
import json
import math

from .plan import read_json
from .runtime import SCHEMAS


def _check(condition, message):
    if not condition:
        raise ValueError(message)


def _records(directory, config, checkpoint):
    previous = None
    size = config["blockSize"]
    count = (config["units"] + size - 1) // size
    _check(checkpoint["nextBlock"] == count, "incomplete checkpoint")
    digest = hashlib.sha256()
    for number in range(count):
        folder = directory / "blocks" / str(number)
        data = (folder / "block.json").read_bytes()
        block = json.loads(data)
        _check(block["block"] == number and block["previous"] == previous
               and block["from"] == number * size and block["to"] == min(config["units"], (number + 1) * size),
               f"block {number}: broken chain")
        previous = {"file": f"blocks/{number}/block.json", "sha256": hashlib.sha256(data).hexdigest()}
        files = block["files"]
        _check(set(files) == {"hashes.bin", "summary.json", "experience.ndjson"}, "unexpected block files")
        for name in ("hashes.bin", "summary.json", "experience.ndjson"):
            contents = (folder / name).read_bytes()
            _check(files[name] == {"bytes": len(contents), "sha256": hashlib.sha256(contents).hexdigest()},
                   f"block {number}: integrity check failed for {name}")
            if name == "hashes.bin":
                digest.update(contents)
            elif name == "experience.ndjson":
                for line in contents.splitlines():
                    row = json.loads(line)
                    _check(block["from"] <= row["unit"] < block["to"], "unit outside its block")
                    yield row
    _check(previous == checkpoint["lastBlock"], "invalid checkpoint.lastBlock")
    _check(digest.hexdigest() == (directory / "results.sha256").read_text().strip(), "results.sha256 mismatch")


def _decision(row, descriptor, seat):
    _check(row["agent"] == descriptor and row["seat"] == row["observation"]["seat"] == seat,
           "wrong agent or seat")
    if "modelSha256" not in descriptor:
        _check("model" not in row, "unexpected model data")
        return None
    sample = row["model"]
    index, mask, actions = sample["index"], sample["mask"], sample["actions"]
    _check(type(index) is int and 0 <= index < 8 and len(mask) == len(actions) == 8
           and all(flag is (action is not None) for flag, action in zip(mask, actions, strict=True))
           and mask[index] and actions[index] == row["action"], "invalid action or mask")
    _check(len(sample["x"]) == 128 and all(0 <= n <= 1 for n in sample["x"])
           and math.isfinite(sample["logProb"]) and sample["logProb"] <= 0
           and math.isfinite(sample["value"]), "invalid model input or prediction")
    return sample


def read_series(directory, config, models, run_ids):
    """Return one trajectory per trainable player and hand in stable series order."""
    manifest = read_json(directory / "manifest.json")
    checkpoint = read_json(directory / "checkpoint.json")
    summary = read_json(directory / "summary.json")
    _check(manifest["status"] == "COMPLETED" and manifest["config"] == config, "wrong or unfinished series")
    _check(manifest["experience"]["schemaVersion"] == SCHEMAS["experienceVersion"], "wrong experience version")
    _check(manifest["runId"] not in run_ids and manifest["runId"] == checkpoint["runId"], "invalid runId")
    run_ids.add(manifest["runId"])
    for player in ("A", "B"):
        key = "agent" + player
        descriptor = manifest[key]
        agent = config[key]
        _check(descriptor == checkpoint[key] and agent == descriptor["agentId"], f"{key} mismatch")
        if agent in models:
            model = models[agent]
            _check(all(descriptor[k] == model[k] for k in ("modelSha256", "modelVersion"))
                   and all(descriptor[k] == SCHEMAS[k] for k in ("observationVersion", "actionVersion")),
                   f"{key}: generation or schema mismatch")
        else:
            _check("modelSha256" not in descriptor, "unregistered model")
    trajectories = []
    actions = {"A": [], "B": []}
    hands = decisions = net = index = 0
    for row in _records(directory, config, checkpoint):
        unit, leg = divmod(hands, 2)
        _check((row["unit"], row["leg"], row["handIndex"]) == (unit, leg, 0), "out-of-order hand")
        if row["type"] == "decision":
            player = row["player"]
            _check(row["decisionIndex"] == index and player in actions, "invalid decision key")
            sample = _decision(row, manifest["agent" + player], leg if player == "A" else 1 - leg)
            if sample and config["agent" + player] == config["agentA"]:
                actions[player].append(sample)
            index += 1
            decisions += 1
            continue
        _check(row["type"] == "end" and row["complete"] is True and row["netA"] + row["netB"] == 0
               and row["initialStacks"] == config["stacks"] and row["bigBlind"] == config["bigBlind"],
               "invalid hand settlement")
        for player, steps in actions.items():
            seat = row["seat" + player]
            chips = row["net" + player]
            _check(seat == (leg if player == "A" else 1 - leg)
                   and row["finalStacks"][seat] - row["initialStacks"][seat] == chips, "wrong payout")
            if steps:
                trajectories.append((steps, chips / row["bigBlind"]))
        actions = {"A": [], "B": []}
        net += row["netA"]
        hands += 1
        index = 0
    _check(index == 0 and summary == checkpoint["summary"] and summary["hands"] == hands == 2 * config["units"]
           and summary["decisions"] == decisions and summary["netA"] == net == -summary["netB"],
           "missing hand end or inconsistent summary")
    return trajectories, summary
