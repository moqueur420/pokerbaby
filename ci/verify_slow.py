"""Compare JUnit discovery and fresh Gradle XML to the reviewed slow-test inventory."""
from collections import Counter
import os
from pathlib import Path
import re
import subprocess
import argparse
import xml.etree.ElementTree as ET


def verify(build, log, forced):
    expected = Counter(Path("ci/slow-tests.tsv").read_text(encoding="utf-8").splitlines())
    inventory = build / "slow-discovered.tsv"
    found = Counter(inventory.read_text(encoding="utf-8").splitlines()) if inventory.exists() else Counter()
    actual = Counter()
    skipped = failed = 0
    for report in (build / "test-results/slowTest").glob("TEST-*.xml"):
        for case in ET.parse(report).iter("testcase"):
            actual[case.attrib["classname"] + "\t" + case.attrib["name"]] += 1
            skipped += case.find("skipped") is not None
            failed += case.find("failure") is not None or case.find("error") is not None
    jdk = subprocess.run(["java", "-version"], capture_output=True, text=True).stderr.splitlines()[0]
    sha = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    count = sum(actual.values())
    summary = (f"**slowTest** {sha} · {os.getenv('GITHUB_EVENT_NAME', 'local')} · {jdk}\n\n"
               f"Expected {sum(expected.values())}, executed {count - skipped}, skipped {skipped}, failed {failed}\n")
    print(summary)
    if os.getenv("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as output:
            output.write(summary)
    if not expected or any(n != 1 for n in expected.values()) or skipped or failed:
        raise SystemExit("Empty or duplicate inventory, skipped or failed tests")
    for label, observed in (("JUnit", found), ("XML", actual)):
        if expected != observed:
            raise SystemExit(f"{label} missing {expected - observed}, unexpected {observed - expected}")
    if forced:
        lines = log.read_text(encoding="utf-8").splitlines()
        tasks = [s.rstrip() for s in lines if re.match(r"^> Task :poker-engine-core:slowTest(?:\s|$)", s)]
        if tasks != ["> Task :poker-engine-core:slowTest"]:
            raise SystemExit(f"Expected a fresh core slowTest, got {tasks}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--forced", action="store_true")
    parser.add_argument("--log", type=Path, default=Path("slow.log"))
    args = parser.parse_args()
    verify(Path("poker-engine-core/build"), args.log, args.forced)
