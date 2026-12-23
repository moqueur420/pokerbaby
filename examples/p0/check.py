"""Побайтная проверка контрольных серий из раздела 19 ТЗ PokerBaby P0."""
import argparse
import hashlib
from pathlib import Path
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="каталог результатов запуска")
    parser.add_argument("--sample", action="store_true", help="проверить config/sample.json")
    args = parser.parse_args()
    base = Path(__file__).resolve().parent / "expected"
    lines = (base / "hands.ndjson").read_bytes().splitlines(keepends=True)
    if len(lines) != 16 or not all(line.endswith(b"\n") and b"\r" not in line for line in lines):
        raise ValueError("Повреждён эталон hands.ndjson")
    hashes = b"".join(hashlib.sha256(line[:-1]).digest() for line in lines)
    digest = hashlib.sha256(hashes).hexdigest().encode("ascii") + b"\n"
    if digest != (base / "results.sha256").read_bytes():
        raise ValueError("Нарушена целостность эталонных историй")
    if args.sample:
        lines = [line for n, line in enumerate(lines) if n // 2 in (0, 3, 6)]
    expected = {"summary.json": (base / "summary.json").read_bytes(),
                "results.sha256": digest, "hands.ndjson": b"".join(lines)}
    errors = 0
    for name, reference in expected.items():
        path = args.directory / name
        try:
            with path.open("rb") as stream:
                actual = stream.read(len(reference) + 1)
        except OSError as err:
            print(err, file=sys.stderr)
            errors += 1
            continue
        if actual == reference:
            print("OK", name)
            continue
        pos = next((i for i, (a, b) in enumerate(zip(actual, reference)) if a != b),
                   min(len(actual), len(reference)))
        line = reference[:pos].count(b"\n") + 1
        print(f"{name} — расхождение на байте {pos + 1}, строка {line}", file=sys.stderr)
        errors += 1
    return int(errors > 0)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError) as err:
        print(err, file=sys.stderr)
        sys.exit(2)
