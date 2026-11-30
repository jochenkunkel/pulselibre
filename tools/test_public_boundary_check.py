#!/usr/bin/env python3
import unittest

from public_boundary_check import find_violations, violation


class PublicBoundaryCheckTests(unittest.TestCase):
    def test_private_research_directories_are_blocked(self):
        for path in (
            "docs/archive/old-study.md",
            "docs/protocol/research/capture-notes.md",
            "docs/research/report.md",
            "tools/research/replay.py",
            "design/mockups/research-v1/prototype.svg",
        ):
            with self.subTest(path=path):
                self.assertEqual("private research path", violation(path))

    def test_known_research_tools_are_blocked(self):
        self.assertEqual("private research tool", violation("tools/fit_inventory.py"))
        self.assertEqual("private research tool", violation("tools/test_btsnoop_summary.py"))
        self.assertEqual("private research tool", violation("tools/garmin_hci_replay.py"))
        self.assertEqual("private research tool", violation("tools/Issue628FieldDiff.java"))
        self.assertEqual("private research tool", violation("tools/db_gap_report.py"))

    def test_raw_capture_formats_are_blocked_case_insensitively(self):
        for path in ("capture.fit", "trace.BTSNOOP", "device.pcap", "capture.PCAPNG"):
            with self.subTest(path=path):
                self.assertEqual("raw capture/data file", violation(path))

    def test_product_and_synthetic_source_code_paths_are_not_blocked(self):
        for path in (
            "app/src/main/java/de/pulselibre/HistorySync.kt",
            "tools/s25_acceptance.py",
            "app/src/test/java/de/pulselibre/SyntheticFitFixtureTest.kt",
        ):
            with self.subTest(path=path):
                self.assertIsNone(violation(path))

    def test_all_findings_are_returned(self):
        self.assertEqual(
            [
                ("docs/research/report.md", "private research path"),
                ("capture.fit", "raw capture/data file"),
            ],
            find_violations(["docs/research/report.md", "capture.fit", "README.md"]),
        )


if __name__ == "__main__":
    unittest.main()
