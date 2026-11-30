#!/usr/bin/env python3
"""One-shot source spelling migration; run in a clean checkout on the migration branch.

Usage: python3 tools/rename_to_pulselibre.py
This preserves persisted and externally consumed compatibility identifiers.
Review the diff, run checks, then open/merge the PR; do not rewrite history.
"""
import argparse
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[1]
OLD = "pulslibre"
NEW = "pulselibre"
TEXT_SUFFIXES = {".kt", ".java", ".kts", ".xml", ".md", ".mdx", ".rst", ".svg",
                 ".html", ".css", ".csv", ".py", ".sh",
                 ".yml", ".yaml", ".properties", ".json", ".txt", ".gradle",
                 ".toml", ".pro", ".gitignore"}
# Immutable names still consumed by existing installations, backups, or PendingIntents.
COMPATIBILITY = (
    "pulslibre_readings.db",
    "de.pulslibre.START_OVERNIGHT",
    "de.pulslibre.END_BAND_ACTIVITY",
    "de.pulslibre.STOP_OVERNIGHT",
    "de.pulslibre.position.START",
    "de.pulslibre.position.STOP",
)
# These are records of past work, not current spelling to migrate.
HISTORICAL_PATH_PREFIXES = (
    "docs/archive/",
    "docs/collaboration/agent-chat/messages/",
    "docs/collaboration/agent-activity/sessions/",
    "docs/collaboration/agent-sync/",
)


def is_historical(relative):
    return relative.as_posix().startswith(HISTORICAL_PATH_PREFIXES)


def replacement_text(original):
    protected = {}
    for index, value in enumerate(COMPATIBILITY):
        marker = f"__PLCOMPAT_TOKEN_{index}__"
        if value in original:
            original = original.replace(value, marker)
            protected[marker] = value
    updated = (original.replace("pulslibre", "pulselibre")
               .replace("Pulslibre", "Pulselibre")
               .replace("PULSLIBRE", "PULSELIBRE")
               .replace("PulseLibre", "PulseLibre"))
    for marker, value in protected.items():
        updated = updated.replace(marker, value)
    return updated

def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT, text=True).strip()

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dry-run", action="store_true",
                        help="report planned path and text changes without applying them")
    args = parser.parse_args()
    if git("status", "--porcelain"):
        raise SystemExit("Working tree is not clean. Commit/stash changes first.")
    branch = git("branch", "--show-current")
    if branch in {"main", "master"}:
        raise SystemExit("Do not run on main. Use the migration branch.")
    paths = [Path(p) for p in git("ls-files").splitlines()]
    moves = []
    for relative in paths:
        if OLD not in relative.as_posix() or is_historical(relative):
            continue
        destination = Path(relative.as_posix().replace(OLD, NEW))
        if (ROOT / destination).exists() and destination not in paths:
            raise SystemExit(f"Destination already exists: {destination}")
        if destination in paths:
            raise SystemExit(f"Tracked destination collision: {destination}")
        moves.append((relative, destination))

    if args.dry_run:
        print(f"Would rename {len(moves)} tracked paths; historical records excluded.")
        print("Would update eligible tracked text files; compatibility identifiers preserved.")
        return

    moved = 0
    changed = 0
    for relative, destination in moves:
        (ROOT / destination).parent.mkdir(parents=True, exist_ok=True)
        subprocess.run(["git", "mv", "--", str(relative), str(destination)],
                       cwd=ROOT, check=True)
        moved += 1
    for raw in git("ls-files").splitlines():
        relative = Path(raw)
        if is_historical(relative):
            continue
        if relative.as_posix() == "tools/rename_to_pulselibre.py":
            continue
        if relative.suffix not in TEXT_SUFFIXES and relative.name not in {".gitignore", "Dockerfile"}:
            continue
        path = ROOT / relative
        try:
            original = path.read_text(encoding="utf-8")
        except (UnicodeError, OSError):
            continue
        updated = replacement_text(original)
        if updated != original:
            path.write_text(updated, encoding="utf-8")
            changed += 1
    print(f"Renamed {moved} tracked paths; updated {changed} text files.")
    print("Inspect remaining legacy identifiers and run compatibility tests.")
    print("Next: git diff --check; git status; targeted Gradle tests; GitHub CI.")

if __name__ == "__main__":
    main()
