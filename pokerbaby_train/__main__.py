"""Run from the repository root with python -m pokerbaby_train."""

import argparse
import json
from pathlib import Path

from .experiment import execute
from .plan import BASELINE, RANGE169
from .runtime import ROOT, doctor


def main():
    parser = argparse.ArgumentParser(prog="python -m pokerbaby_train")
    commands = parser.add_subparsers(dest="command", required=True)
    baseline = commands.add_parser("verify-baseline", help="audit the locked P1.7 and P1.7.1 archives read-only")
    baseline.add_argument("--root", type=Path, default=ROOT / "build/p1",
                          help="parent of run01 and range169-01")
    check = commands.add_parser("doctor", help="check the Java distribution, Python packages and device")
    check.add_argument("--device", choices=["cpu", "auto", "cuda"], default="auto")
    check.add_argument("--policy-profile", choices=[BASELINE, RANGE169], default=BASELINE)
    check.add_argument("--out", type=Path, default=Path("build/p1"), help="directory to probe for write access")
    for name, description in (("plan", "write a resolved run and PB1 configs without dealing hands"),
                              ("train", "run training and any scheduled selection series")):
        command = commands.add_parser(name, help=description)
        command.add_argument("--config", type=Path, required=True)
        command.add_argument("--out", type=Path, required=True)
        command.add_argument("--reference-run", type=Path,
                             help="completed P1.7 baseline (required for paired range169-v1 runs)")
    commands.add_parser("resume", help="continue a planned or interrupted run").add_argument("--run", type=Path, required=True)
    args = parser.parse_args()
    try:
        if args.command == "verify-baseline":
            from .registry import verify_baseline
            result = verify_baseline(args.root)
        elif args.command == "doctor":
            result = doctor(args.device, args.out, args.policy_profile)
        elif args.command == "resume":
            result = execute("resume", args.run)
        else:
            result = execute(args.command, args.out, args.config, reference_run=args.reference_run)
        print(json.dumps(result, indent=2, sort_keys=True))
    except (ValueError, KeyError, OSError, ImportError, RuntimeError) as error:
        parser.exit(2, f"{args.command}: {error}\n")


if __name__ == "__main__":
    main()
