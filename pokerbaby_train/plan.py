"""Strict version-1 plans. No file writes or model initialization during validation."""

import hashlib
import json
from pathlib import Path

LONG_MAX = (1 << 63) - 1
BOTS = ("calling-v1", "random-v1", "tight-v1", "aggressive-v1", "heuristic-v1")
PPO = {
    "profile": "ppo-v1", "gamma": 1.0, "lambda": 0.95, "epsilon": 0.2,
    "optimizer": "Adam", "learningRate": 0.0003, "epochs": 4, "miniBatchSize": 256,
    "maxGradNorm": 0.5, "valueCoefficient": 0.5, "entropyCoefficient": 0.01,
    "normalizationEpsilon": 1e-8,
}
POOL = {"profile": "pool-v1", "self": 0.5, "baseline": 0.25, "previous": 0.25, "maxPrevious": 5}
LIMITS = {"threads": 256, "blockSize": 100_000, "maxTables": 2**31 - 1,
          "batchSize": 2**31 - 1, "collectMillis": LONG_MAX, "timeoutMillis": LONG_MAX}


def _unique(items):
    result = {}
    for key, value in items:
        if key in result:
            raise ValueError(f"{key}: duplicate field")
        result[key] = value
    return result


def read_json(path: Path):
    try:
        return json.loads(path.read_text(encoding="utf-8-sig"), object_pairs_hook=_unique)
    except ValueError as exc:
        raise ValueError(f"{path}: {exc}") from exc


def _fields(obj, name, required, optional=()):
    if not isinstance(obj, dict):
        raise ValueError(f"{name}: expected an object")
    for key in obj:
        if key not in required and key not in optional:
            raise ValueError(f"{name}.{key}: unknown field")
    for key in required:
        if key not in obj:
            raise ValueError(f"{name}.{key}: required field")


def _number(value, name, maximum, minimum=1):
    if type(value) is not int or not minimum <= value <= maximum:
        raise ValueError(f"{name}: expected an integer in [{minimum}, {maximum}]")


def _seed(value, name):
    try:
        if isinstance(value, str) and str(int(value)) == value and -2**63 <= int(value) <= LONG_MAX:
            return value
    except ValueError:
        pass
    raise ValueError(f"{name}: expected a canonical decimal string in Java long range")


def stream(seed: str, domain: str) -> str:
    """Stable independent streams for planning, initialization and shuffling. PB1 owns gameplay."""
    key = f"PokerBaby-P1|{seed}|{domain}".encode("ascii")
    return str(int.from_bytes(hashlib.sha256(key).digest()[:8], "big", signed=True))


def _evaluation(value, seed):
    if value == "off":
        return {"profile": "off"}
    if isinstance(value, str):
        value = {"profile": value}
    _fields(value, "evaluation", ["profile"], ["selectionSeed", "finalSeed"])
    if value["profile"] != "paired-v1":
        raise ValueError("evaluation: expected off or paired-v1")
    result = {"profile": "paired-v1", "everyIterations": 10, "selectionPairsPerBot": 1000,
              "finalPairsPerBot": 20_000, "opponents": list(BOTS)}
    for key in ("selectionSeed", "finalSeed"):
        result[key] = _seed(value.get(key, stream(seed, key)), "evaluation." + key)
    if result["selectionSeed"] == result["finalSeed"]:
        raise ValueError("evaluation.finalSeed: overlaps selectionSeed")
    return result


def expand(config: dict) -> dict:
    _fields(config, "plan", ["planVersion", "seed", "device", "iterations", "pairsPerIteration",
                             "table", "opponents", "ppo", "simulation", "evaluation"])
    if type(config["planVersion"]) is not int or config["planVersion"] != 1:
        raise ValueError("planVersion: expected integer version 1")
    seed = _seed(config["seed"], "seed")
    if config["device"] not in ("cpu", "auto", "cuda"):
        raise ValueError("device: expected cpu, auto or cuda")
    if config["opponents"] != "pool-v1":
        raise ValueError("opponents: expected pool-v1")
    if config["ppo"] != "ppo-v1":
        raise ValueError("ppo: expected ppo-v1")
    _number(config["iterations"], "iterations", 2**31 - 1)
    _number(config["pairsPerIteration"], "pairsPerIteration", LONG_MAX // 200_000)
    if config["pairsPerIteration"] % 20:
        raise ValueError("pairsPerIteration: must be a multiple of 20")
    table = config["table"]
    _fields(table, "table", ["stacks", "smallBlind", "bigBlind", "buttonSeat"])
    stacks = table["stacks"]
    if not isinstance(stacks, list) or len(stacks) != 2:
        raise ValueError("table.stacks: expected two stacks")
    for i, stack in enumerate(stacks):
        _number(stack, f"table.stacks[{i}]", 10**12)
    if stacks[0] != stacks[1]:
        raise ValueError("table.stacks: paired mode requires equal stacks")
    _number(table["buttonSeat"], "table.buttonSeat", 1, 0)
    _number(table["bigBlind"], "table.bigBlind", 10**12)
    _number(table["smallBlind"], "table.smallBlind", table["bigBlind"])
    if stacks[0] <= table["smallBlind"]:
        raise ValueError("table.stacks: forced settlement after blinds leaves no training decisions")
    _fields(config["simulation"], "simulation", LIMITS)
    for name, limit in LIMITS.items():
        _number(config["simulation"][name], "simulation." + name, limit)
    evaluation = _evaluation(config["evaluation"], seed)
    if evaluation["profile"] != "off" and config["iterations"] < evaluation["everyIterations"]:
        raise ValueError("iterations: no generation available for paired-v1 selection")
    return {**config, "ppo": PPO.copy(), "opponents": {**POOL, "bots": list(BOTS)}, "evaluation": evaluation,
            "mode": "paired", "history": "none", "protocol": "PB1", "configVersion": 1,
            "streams": {name: stream(seed, name) for name in ("init", "shuffle", "training")}}


def generation(number: int) -> str:
    return f"G{number}"


def _opponents(plan, k):
    pairs = plan["pairsPerIteration"]
    pool = plan["opponents"]
    previous = min(k, pool["maxPrevious"])
    yield generation(k), int(pairs * pool["self"])
    baseline = int(pairs * pool["baseline"])
    historical = int(pairs * pool["previous"])
    if not previous:
        baseline += historical
    for bot in pool["bots"]:
        yield bot, baseline // len(pool["bots"])
    if previous:
        each, extra = divmod(historical, previous)
        for offset in range(previous):
            yield generation(k - 1 - offset), each + (offset < extra)


def series_configs(plan: dict):
    """Yield the actual P0 config for each meeting, in iteration and opponent order."""
    evaluation = plan["evaluation"]
    reserved = {evaluation[k] for k in ("selectionSeed", "finalSeed") if k in evaluation}
    used = set()
    for k in range(plan["iterations"]):
        for i, (other, units) in enumerate(_opponents(plan, k)):
            name = f"i{k:04d}-{i:02d}"
            seed = stream(plan["streams"]["training"], name)
            if seed in reserved or seed in used:
                raise ValueError(f"series.{name}.seed: overlapping training or evaluation deals")
            used.add(seed)
            config = {key: plan[key] for key in ("configVersion", "protocol", "mode", "history")}
            config.update(plan["table"], seed=seed, units=units, agentA=generation(k), agentB=other,
                          threads=plan["simulation"]["threads"], blockSize=plan["simulation"]["blockSize"])
            yield k, name, config
