"""Validate and stream only the committed PB1 prefix. Java owns all poker rules."""

import hashlib
import json
import math

from .plan import decode_json, read_json
from .runtime import SCHEMAS, file_sha

CARDS = {rank + suit: 4 * r + s for r, rank in enumerate("23456789TJQKA")
         for s, suit in enumerate("cdhs")}
STREETS = {"PREFLOP": (0, 0), "FLOP": (1, 3), "TURN": (2, 4), "RIVER": (3, 5)}


def _check_cards(view, x):
    _check(view["street"] in STREETS, "unknown street")
    street, count = STREETS[view["street"]]
    hole, board = view["holeCards"], view["board"]
    _check(len(hole) == 2 and len(board) == count and len(set(hole + board)) == count + 2
           and all(c in CARDS for c in hole + board),
           "wrong visible cards for street")
    expected = [0] * 108
    expected[104 + street] = 1
    for card in hole:
        expected[CARDS[card]] = 1
    for card in board:
        expected[52 + CARDS[card]] = 1
    _check(x[:108] == expected, "model cards or street disagree with observation")


def _check(condition, message):
    if not condition:
        raise ValueError(message)


def _identity(directory, config, models, run_ids, expected):
    manifest = read_json(directory / "manifest.json")
    checkpoint = read_json(directory / "checkpoint.json")
    summary = read_json(directory / "summary.json")
    _check(manifest["status"] == "COMPLETED" and manifest["config"] == config
           and manifest["protocol"] == config["protocol"] == "PB1" and config["mode"] == "paired",
           "wrong or unfinished series")
    experience = manifest["experience"]
    _check(experience["mode"] == "ndjson" and experience["schemaVersion"] == SCHEMAS["experienceVersion"]
           and isinstance(experience["parameters"], dict),
           "wrong experience version")
    if expected is not None:
        _check(experience["parameters"] == expected, "experience belongs to another series or experiment")
    run_id = manifest["runId"]
    _check(isinstance(run_id, str) and run_id and run_id not in run_ids, "invalid or repeated runId")
    run_ids.add(run_id)
    identity = {key: value for key, value in config.items() if key != "threads"}
    encoded = json.dumps(identity, sort_keys=True, separators=(",", ":")).encode()
    _check(type(checkpoint["checkpointVersion"]) is int and checkpoint["checkpointVersion"] == 1
           and checkpoint["configSha256"] == hashlib.sha256(encoded).hexdigest()
           and all(checkpoint[key] == manifest[key] for key in
                   ("runId", "revision", "protocol", "experience", "agentA", "agentB")),
           "checkpoint identity mismatch")
    _check(summary == checkpoint["summary"] and all(type(n) is int for n in summary.values()),
           "inconsistent series summary")
    for key in ("agentA", "agentB"):
        descriptor = manifest[key]
        agent = config[key]
        _check(agent == descriptor["agentId"], f"{key} mismatch")
        if agent in models:
            model = models[agent]
            _check(all(descriptor[k] == model[k] for k in ("agentId", "modelSha256", "modelVersion"))
                   and all(descriptor[k] == SCHEMAS[k] for k in ("observationVersion", "actionVersion")),
                   f"{key}: generation or schema mismatch")
        else:
            _check(descriptor == {"agentId": agent, "observationVersion": "player-view-v1",
                                  "actionVersion": "core-action-v1"}, "unregistered model or wrong bot schema")
    return manifest, checkpoint


def _blocks(directory, config, checkpoint):
    previous = None
    size = config["blockSize"]
    count = (config["units"] + size - 1) // size
    _check(type(checkpoint["nextBlock"]) is int and checkpoint["nextBlock"] == count, "incomplete checkpoint")
    digest = hashlib.sha256()
    totals = dict.fromkeys(checkpoint["summary"], 0)
    names = {"hashes.bin", "summary.json", "experience.ndjson"}
    if config["history"] != "none":
        names.add("hands.ndjson")
    for number in range(count):
        folder = directory / "blocks" / str(number)
        data = (folder / "block.json").read_bytes()
        block = decode_json(data)
        start, stop = number * size, min(config["units"], (number + 1) * size)
        hands = 2 * (stop - start)
        _check(all(type(block[key]) is int for key in ("block", "from", "to", "hands"))
               and block["block"] == number and block["previous"] == previous and block["hands"] == hands
               and block["from"] == start and block["to"] == stop, f"block {number}: broken chain")
        previous = {"file": f"blocks/{number}/block.json", "sha256": hashlib.sha256(data).hexdigest()}
        files = block["files"]
        _check(files.keys() == names, f"block {number}: unexpected block files")
        for name in sorted(names):
            if name == "hands.ndjson":
                # History can be large. Its contents are never inputs to the trainer.
                length, sha = (folder / name).stat().st_size, file_sha(folder / name)
            else:
                contents = (folder / name).read_bytes()
                length, sha = len(contents), hashlib.sha256(contents).hexdigest()
            _check(type(files[name]["bytes"]) is int and files[name] == {"bytes": length, "sha256": sha},
                   f"block {number}: integrity check failed for {name}")
            if name == "hashes.bin":
                _check(length == 32 * hands, f"block {number}: wrong hand hash count")
                digest.update(contents)
            elif name == "summary.json":
                summary = decode_json(contents)
                _check(summary.keys() == totals.keys() and all(type(n) is int for n in summary.values())
                       and summary["units"] == stop - start and summary["hands"] == hands
                       and summary["netA"] == -summary["netB"], f"block {number}: inconsistent summary")
                for key, value in summary.items():
                    totals[key] += value
            elif name == "experience.ndjson":
                experience = contents
        yield start, stop, summary, experience
    _check(previous == checkpoint["lastBlock"], "invalid checkpoint.lastBlock")
    _check(totals == checkpoint["summary"], "block summaries differ from checkpoint")
    _check(digest.hexdigest() == (directory / "results.sha256").read_text().strip(), "results.sha256 mismatch")


def _valid_action(action):
    if not isinstance(action, dict):
        return False
    if action.get("type") in ("BET", "RAISE"):
        return action.keys() == {"type", "to"} and type(action["to"]) is int and action["to"] > 0
    return action.keys() == {"type"} and action["type"] in ("FOLD", "CALL", "CHECK")


def _decision(row, descriptor, seat, config):
    view = row["observation"]
    _check(row["agent"] == descriptor and type(row["seat"]) is type(view["seat"]) is int
           and row["seat"] == view["seat"] == seat and view["startingStacks"] == config["stacks"]
           and all(view[key] == config[key] for key in ("smallBlind", "bigBlind", "buttonSeat")),
           "wrong agent, observation or seat")
    _check(_valid_action(row["action"]), "invalid applied action")
    if "modelSha256" not in descriptor:
        _check("model" not in row, "unexpected model data")
        return None
    sample = row["model"]
    index, mask, actions = sample["index"], sample["mask"], sample["actions"]
    _check(type(index) is int and 0 <= index < 8 and len(mask) == len(actions) == 8
           and all(flag is (action is not None) and (not flag or _valid_action(action))
                   for flag, action in zip(mask, actions, strict=True))
           and mask[index] and actions[index] == row["action"], "invalid action or mask")
    _check(len(sample["x"]) == 128 and all(type(n) in (float, int) and 0 <= n <= 1 for n in sample["x"])
           and all(type(n) in (float, int) and math.isfinite(n) for n in (sample["logProb"], sample["value"]))
           and sample["logProb"] <= 0, "invalid model input or prediction")
    _check_cards(view, sample["x"])
    return sample


def hand_rewards(end, config):
    """Verify the settled stacks by seat, then return one reward in BB per logical player."""
    _check(end["type"] == "end" and end["complete"] is True, "expected a completed hand")
    initial, final, blind = end["initialStacks"], end["finalStacks"], end["bigBlind"]
    _check(type(blind) is int and blind == config["bigBlind"] and blind > 0
           and initial == config["stacks"] and isinstance(final, list) and len(final) == 2
           and all(type(n) is int and n >= 0 for n in initial + final)
           and type(end["netA"]) is int and type(end["netB"]) is int and end["netA"] + end["netB"] == 0,
           "invalid hand settlement")
    rewards = {}
    for player in ("A", "B"):
        seat = end["seat" + player]
        chips = end["net" + player]
        _check(type(seat) is int and seat in (0, 1)
               and seat == (end["leg"] if player == "A" else 1 - end["leg"])
               and final[seat] - initial[seat] == chips, f"wrong payout for {player}")
        rewards[player] = chips / blind
    return rewards


def _read_block(start, stop, summary, contents, manifest, players, trajectories, on_end, on_decision):
    config = manifest["config"]
    actions = {"A": [], "B": []}
    hands = decisions = net = index = zero = wins_a = wins_b = 0
    for line in contents.splitlines():
        row = decode_json(line)
        unit, leg = divmod(hands, 2)
        unit += start
        _check(unit < stop and all(type(row[key]) is int for key in ("unit", "leg", "handIndex"))
               and (row["unit"], row["leg"], row["handIndex"]) == (unit, leg, 0),
               f"out-of-order hand, expected unit={unit} leg={leg}")
        if row["type"] == "decision":
            player = row["player"]
            _check(type(row["decisionIndex"]) is int and row["decisionIndex"] == index and player in actions,
                   f"invalid decision key at unit={unit} leg={leg} decisionIndex={index}")
            sample = _decision(row, manifest["agent" + player], leg if player == "A" else 1 - leg, config)
            if on_decision is not None:
                on_decision(row)
            if sample and player in players:
                sample["key"] = (manifest["runId"], unit, leg, row["handIndex"], index, player)
                actions[player].append(sample)
            index += 1
            decisions += 1
            continue
        rewards = hand_rewards(row, config)
        for player, steps in actions.items():
            if steps:
                trajectories.append((steps, rewards[player]))
        if on_end is not None:
            on_end(row)
        actions = {"A": [], "B": []}
        net += row["netA"]
        wins_a += row["netA"] > 0
        wins_b += row["netB"] > 0
        zero += index == 0
        hands += 1
        index = 0
    _check(index == 0 and summary["hands"] == hands and summary["decisions"] == decisions
           and summary["zeroDecisionHands"] == zero and summary["netA"] == net
           and summary["winsA"] == wins_a and summary["winsB"] == wins_b
           and summary["ties"] == hands - wins_a - wins_b, "missing hand end or inconsistent summary")


def read_series(directory, config, models, run_ids, expected=None, trainable=None, on_end=None,
                verify_only=False, on_decision=None):
    """Check all sealed blocks. Only the current generation can contribute PPO samples."""
    try:
        manifest, checkpoint = _identity(directory, config, models, run_ids, expected)
        current = []
        purpose = manifest["experience"]["parameters"].get("purpose")
        _check(purpose in ("training", "selection"), "unknown experience purpose")
        if purpose == "training" and config["agentA"] in models:
            current = [p for p in ("A", "B") if config["agent" + p] == config["agentA"]]
        if trainable is None:
            trainable = current
        _check(trainable == current, "wrong training participants")
        trajectories = []
        for start, stop, summary, contents in _blocks(directory, config, checkpoint):
            if not verify_only:
                _read_block(start, stop, summary, contents, manifest, trainable, trajectories, on_end, on_decision)
        return trajectories, checkpoint["summary"]
    except (ValueError, KeyError, TypeError, AttributeError, OverflowError) as error:
        raise ValueError(f"{directory.name}: invalid experience: {error}") from error
