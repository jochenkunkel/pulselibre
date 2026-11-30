#!/usr/bin/env python3
"""Reject known private research paths and raw-capture file types in public Git."""

from __future__ import annotations

import subprocess
import sys
from pathlib import PurePosixPath
from typing import Iterable

PRIVATE_PREFIXES = (
    "docs/archive/",
    "docs/protocol/research/",
    "docs/research/",
    "tools/research/",
    "design/mockups/research-v1/",
)
PRIVATE_PATHS = frozenset(
    {
        "tools/btsnoop_summary.py",
        "tools/test_btsnoop_summary.py",
        "tools/fit_field_survey.py",
        "tools/fit_inventory.py",
        "tools/test_fit_inventory.py",
        "tools/fit_msg233_neighbourhood.py",
        "tools/test_fit_msg233_neighbourhood.py",
        "tools/garmin_hci_replay.py",
        "tools/test_garmin_hci_replay.py",
        "tools/garmin_fileaccess_replay.py",
        "tools/test_garmin_fileaccess_replay.py",
        "tools/test_att_error_response_queue.py",
        "tools/issue628fielddiff.java",
        "tools/issue628replay.java",
        "tools/db_gap_report.py",
        "tools/test_db_gap_report.py",
    }
)
RAW_CAPTURE_SUFFIXES = frozenset({".fit", ".btsnoop", ".pcap", ".pcapng"})


def violation(path: str) -> str | None:
    normalized = path.replace("\\", "/").lstrip("./")
    lowered = normalized.lower()
    if any(lowered.startswith(prefix) for prefix in PRIVATE_PREFIXES):
        return "private research path"
    if lowered in PRIVATE_PATHS:
        return "private research tool"
    if PurePosixPath(lowered).suffix in RAW_CAPTURE_SUFFIXES:
        return "raw capture/data file"
    return None


def find_violations(paths: Iterable[str]) -> list[tuple[str, str]]:
    return [(path, reason) for path in paths if (reason := violation(path))]


def tracked_paths() -> list[str]:
    result = subprocess.run(
        ["git", "ls-files", "-z"],
        check=True,
        stdout=subprocess.PIPE,
    )
    return [path.decode("utf-8", errors="surrogateescape") for path in result.stdout.split(b"\0") if path]


def main() -> int:
    findings = find_violations(tracked_paths())
    if findings:
        for path, reason in findings:
            print(f"::error file={path}::{reason} must not be published in pulselibre")
        return 1
    print("Public research-boundary check passed.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
