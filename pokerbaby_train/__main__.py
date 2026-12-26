"""Run from the repository root with python -m pokerbaby_train."""

import argparse
import json
from pathlib import Path

from .experiment import execute
from .runtime import doctor


def main():
    parser = argparse.ArgumentParser(prog="python -m pokerbaby_train")
    commands = parser.add_subparsers(dest="command", required=True)
    check = commands.add_parser("doctor", help="check the Java distribution, Python packages and device")
    check.add_argument("--device", choices=["cpu", "auto", "cuda"], default="auto")
    check.add_argument("--out", type=Path, default=Path("build/p1"), help="directory to probe for write access")
    for name, description in (("plan", "write a resolved run and PB1 configs without dealing hands"),
                              ("train", "run training with evaluation off")):
        command = commands.add_parser(name, help=description)
        command.add_argument("--config", type=Path, required=True)
        command.add_argument("--out", type=Path, required=True)
    commands.add_parser("resume", help="continue a short training run").add_argument("--run", type=Path, required=True)
    args = parser.parse_args()
    try:
        if args.command == "doctor":
            result = doctor(args.device, args.out)
        elif args.command == "resume":
            result = execute("resume", args.run)
        else:
            result = execute(args.command, args.out, args.config)
        print(json.dumps(result, indent=2, sort_keys=True))
    except (ValueError, KeyError, OSError, ImportError, RuntimeError) as error:
        parser.exit(2, f"{args.command}: {error}\n")


if __name__ == "__main__":
    main()
