#!/usr/bin/env python3
"""One-shot source spelling migration; run in a clean checkout on the migration branch.

Usage: python3 tools/rename_to_pulselibre.py
This deliberately preserves compatibility identifiers such as the Android applicationId.
Review the diff, run checks, then open/merge the PR; do not rewrite history.
"""
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[1]
OLD = "pulslibre"
NEW = "pulselibre"
TEXT_SUFFIXES = {".kt", ".java", ".kts", ".xml", ".md", ".py", ".sh",
                 ".yml", ".yaml", ".properties", ".json", ".txt", ".gradle",
                 ".toml", ".pro", ".gitignore"}
COMPATIBILITY = {
    # Persisted package name; changing it would make Android treat this as a new app.
    'applicationId = "de.pulselibre"': 'applicationId = "de.pulselibre"',
}

def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT, text=True).strip()

def main():
    if git("status", "--porcelain"):
        raise SystemExit("Working tree is not clean. Commit/stash changes first.")
    branch = git("branch", "--show-current")
    if branch in {"main", "master"}:
        raise SystemExit("Do not run on main. Use the migration branch.")
    paths = [Path(p) for p in git("ls-files").splitlines()]
    moved = 0
    changed = 0
    for relative in paths:
        if OLD not in relative.as_posix():
            continue
        destination = Path(relative.as_posix().replace(OLD, NEW))
        target = ROOT / destination
        if target.exists():
            raise SystemExit(f"Destination already exists: {destination}")
        target.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run(["git", "mv", "--", str(relative), str(destination)],
                       cwd=ROOT, check=True)
        moved += 1
    for raw in git("ls-files").splitlines():
        relative = Path(raw)
        if relative.suffix not in TEXT_SUFFIXES and relative.name not in {".gitignore", "Dockerfile"}:
            continue
        path = ROOT / relative
        try:
            original = path.read_text(encoding="utf-8")
        except (UnicodeError, OSError):
            continue
        updated = original.replace("pulslibre", "pulselibre").replace("PULSLIBRE", "PULSELIBRE")
        # Android applicationId is already the correct legacy ID.
        for key, value in COMPATIBILITY.items():
            if key in original:
                updated = updated.replace(key, value)
        if updated != original:
            path.write_text(updated, encoding="utf-8")
            changed += 1
    print(f"Renamed {moved} tracked paths; updated {changed} text files.")
    print("Inspect compatibility-sensitive persisted identifiers and runner paths.")
    print("Next: git diff --check; git status; targeted Gradle tests; GitHub CI.")

if __name__ == "__main__":
    main()
