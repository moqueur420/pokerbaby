"""Exercise the failure paths against copies of the latest real reports."""
import os
from pathlib import Path
import shutil
import tempfile
import unittest
import xml.etree.ElementTree as ET

from verify_slow import verify, verify_simulation


class SlowReports(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.log = self.root / "slow.log"
        self.log.write_text("> Task :poker-engine-core:slowTest\n")
        build = Path("poker-engine-core/build")
        shutil.copy(build / "slow-discovered.tsv", self.root)
        results = Path("test-results/slowTest")
        folder = self.root / results
        folder.mkdir(parents=True)
        for report in (build / results).glob("TEST-*.xml"):
            shutil.copy(report, folder)
        self.report = next(folder.glob("TEST-*HandEvaluatorVerificationTest.xml"))
        verify(self.root, self.log, True)

    def test_missing_case(self):
        tree = ET.parse(self.report)
        tree.getroot().remove(tree.find("testcase"))
        tree.write(self.report)
        with self.assertRaisesRegex(SystemExit, "XML missing"):
            verify(self.root, self.log, True)

    def test_duplicate_replacing_another_case(self):
        tree = ET.parse(self.report)
        first, second, *_ = tree.findall("testcase")
        second.set("name", first.get("name"))
        tree.write(self.report)
        with self.assertRaisesRegex(SystemExit, "XML missing"):
            verify(self.root, self.log, True)

    def test_cached_task(self):
        for status in ("UP-TO-DATE", "FROM-CACHE"):
            self.log.write_text("> Task :poker-engine-core:slowTest " + status)
            with self.assertRaisesRegex(SystemExit, "fresh"):
                verify(self.root, self.log, True)


class SimulationReports(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.log = self.root / "slow.log"
        self.log.write_text("> Task :poker-engine-simulation:slowTest\n")
        results = Path("test-results/slowTest")
        folder = self.root / results
        folder.mkdir(parents=True)
        self.report = folder / "TEST-io.pokerbaby.engine.MillionHandsTest.xml"
        shutil.copy(Path("poker-engine-simulation/build") / results / self.report.name, self.report)
        verify_simulation(self.root, self.log, True)

    def test_bad_output(self):
        self.report.write_text(self.report.read_text(encoding="utf-8").replace("1807770", "1807771"),
                               encoding="utf-8")
        with self.assertRaisesRegex(SystemExit, "changed"):
            verify_simulation(self.root, self.log, True)

    def test_skipped(self):
        tree = ET.parse(self.report)
        ET.SubElement(tree.find("testcase"), "skipped")
        tree.write(self.report)
        with self.assertRaisesRegex(SystemExit, "skipped"):
            verify_simulation(self.root, self.log, True)

    def test_not_fresh(self):
        for status in ("UP-TO-DATE", "FROM-CACHE"):
            self.log.write_text("> Task :poker-engine-simulation:slowTest " + status)
            with self.assertRaisesRegex(SystemExit, "fresh"):
                verify_simulation(self.root, self.log, True)


if __name__ == "__main__":
    # Synthetic failures are expected here and must not enter the real workflow summary.
    os.environ.pop("GITHUB_STEP_SUMMARY", None)
    unittest.main(buffer=True)
