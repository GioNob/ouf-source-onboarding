import tempfile
import unittest
from pathlib import Path
import xml.etree.ElementTree as ET

from scripts.ci.check_installer_surefire import METHOD, SUITE, check


class InstallerSurefireTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.report = Path(directory.name) / "report.xml"
        self.suite = ET.Element("testsuite", name=SUITE, tests="2", skipped="0", errors="0", failures="0")
        ET.SubElement(self.suite, "testcase", classname=SUITE, name="otherTest")
        self.case = ET.SubElement(self.suite, "testcase", classname=SUITE, name=METHOD)

    def verify(self):
        ET.ElementTree(self.suite).write(self.report)
        return check(self.report)

    def test_passing_report(self):
        self.assertEqual(self.verify(), 2)
        self.case.set("name", METHOD + "(CapturedOutput)")
        self.assertEqual(self.verify(), 2)

    def test_missing_or_unreadable_report(self):
        with self.assertRaises(FileNotFoundError):
            check(self.report)
        self.report.write_text("<testsuite>")
        with self.assertRaises(ET.ParseError):
            check(self.report)

    def test_similar_name_or_wrong_class_is_not_evidence(self):
        self.case.set("name", METHOD + "Other")
        with self.assertRaises(ValueError):
            self.verify()
        self.case.set("name", METHOD)
        self.case.set("classname", "OtherTest")
        with self.assertRaises(ValueError):
            self.verify()

    def test_duplicate_method(self):
        self.suite.find("testcase").set("name", METHOD)
        with self.assertRaises(ValueError):
            self.verify()

    def test_skip_failure_or_error_even_if_totals_are_zero(self):
        for tag in ("skipped", "failure", "error"):
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                self.case[:] = [ET.Element(tag)]
                self.verify()

    def test_inconsistent_totals(self):
        self.suite.set("skipped", "1")
        with self.assertRaises(ValueError):
            self.verify()
        self.suite.set("skipped", "0")
        self.suite.set("tests", "3")
        with self.assertRaises(ValueError):
            self.verify()
