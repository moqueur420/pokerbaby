"""Versioned training plans. No file writes or model initialization during validation."""

import hashlib
import json
from pathlib import Path

LONG_MAX = (1 << 63) - 1
BASELINE = "baseline-v1"
RANGE169 = "range169-v1"
ENCODING = {"version": "joint-suits-v1", "classRanks": "AKQJT98765432", "classes": 169,
            "externalWidth": 128, "internalWidth": 297, "actions": 8, "linearAccumulator": "float64"}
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


def _invalid_constant(token):
    raise ValueError(f"non-finite JSON number: {token}")


def decode_json(data):
    return json.loads(data, object_pairs_hook=_unique, parse_constant=_invalid_constant)


def read_json(path: Path):
    try:
        return decode_json(path.read_bytes())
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


def _evaluation(value, seed, version=1):
    if value == "off":
        return {"profile": "off"}
    if isinstance(value, str):
        value = {"profile": value}
    streams = ["selectionSeed", "finalSeed"]
    if version == 2:
        streams.append("comparisonSeed")
    _fields(value, "evaluation", ["profile"], streams)
    if value["profile"] != "paired-v1":
        raise ValueError("evaluation: expected off or paired-v1")
    result = {"profile": "paired-v1", "everyIterations": 10, "selectionPairsPerBot": 1000,
              "finalPairsPerBot": 20_000, "opponents": list(BOTS)}
    used = {}
    for key in streams:
        number = _seed(value.get(key, stream(seed, key)), "evaluation." + key)
        if number in used:
            raise ValueError(f"evaluation.{key}: overlaps {used[number]}")
        used[number] = key
        result[key] = number
    if version == 2:
        result["selectionRule"] = "highest-mean-bb100-trained-then-earliest"
        result["strategy"] = {"version": "strategy-v1", "riverBluffMax": 0.25, "riverValueMin": 0.75}
    return result


def expand(config: dict) -> dict:
    _fields(config, "plan", ["planVersion", "seed", "device", "iterations", "pairsPerIteration",
                             "table", "opponents", "ppo", "simulation", "evaluation"], ["policyProfile"])
    version = config["planVersion"]
    if type(version) is not int or version not in (1, 2):
        raise ValueError("planVersion: expected integer version 1 or 2")
    if version == 1 and "policyProfile" in config:
        raise ValueError("policyProfile: unsupported in planVersion 1")
    if version == 2 and config.get("policyProfile") != RANGE169:
        raise ValueError(f"planVersion 2 requires policyProfile={RANGE169}")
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
    evaluation = _evaluation(config["evaluation"], seed, version)
    if evaluation["profile"] != "off" and config["iterations"] < evaluation["everyIterations"]:
        raise ValueError("iterations: no generation available for paired-v1 selection")
    if version == 2 and evaluation["profile"] != "off":
        # Paired frequencies and synthetic Java positions must describe the same table.
        if table != {"stacks": [10000, 10000], "smallBlind": 50, "bigBlind": 100, "buttonSeat": 0}:
            raise ValueError("table: range probes require stacks 10000, blinds 50/100 and button 0")
        if config["iterations"] % evaluation["everyIterations"]:
            raise ValueError("iterations: last range169 generation must be a selection point")
    extra = {"encoding": ENCODING.copy()} if version == 2 else {}
    return {**config, **extra, "ppo": PPO.copy(), "opponents": {**POOL, "bots": list(BOTS)}, "evaluation": evaluation,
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


def config_for(plan, generation_id, opponent, seed, units):
    fields = {key: plan[key] for key in ("configVersion", "protocol", "mode", "history")}
    fields.update(plan["table"], seed=seed, units=units, agentA=generation_id, agentB=opponent,
                  threads=plan["simulation"]["threads"], blockSize=plan["simulation"]["blockSize"])
    return fields


def reservations(plan):
    return {plan["evaluation"][k]: k for k in ("selectionSeed", "finalSeed", "comparisonSeed")
            if k in plan["evaluation"]}


def series_configs(plan: dict):
    """Yield the actual P0 config for each meeting, in iteration and opponent order."""
    used = reservations(plan)
    for k in range(plan["iterations"]):
        for i, (other, units) in enumerate(_opponents(plan, k)):
            name = f"i{k:04d}-{i:02d}"
            seed = stream(plan["streams"]["training"], name)
            if seed in used:
                raise ValueError(f"series.{name}.seed: overlapping deals with {used[seed]} ({seed})")
            used[seed] = name
            yield k, name, config_for(plan, generation(k), other, seed, units)


def selection_configs(plan):
    """All candidates and G0 deliberately reuse exactly the same PB1 deals."""
    evaluation = plan["evaluation"]
    if evaluation["profile"] == "off":
        return
    for k in range(0, plan["iterations"] + 1, evaluation["everyIterations"]):
        for i, bot in enumerate(evaluation["opponents"]):
            yield k, f"s{k:04d}-{i:02d}", config_for(
                plan, generation(k), bot, evaluation["selectionSeed"], evaluation["selectionPairsPerBot"])
