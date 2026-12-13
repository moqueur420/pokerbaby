"""Exercise the failure paths against copies of the latest real reports."""
from pathlib import Path
import shutil
import tempfile
import unittest
import xml.etree.ElementTree as ET

from verify_slow import verify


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


if __name__ == "__main__":
    unittest.main()
