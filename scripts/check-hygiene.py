#!/usr/bin/env python3
"""Checks tracked repository files for private/local paths or hostnames and validates CHANGELOG.md."""

from __future__ import annotations

import argparse
import importlib.util
import re
import subprocess
import sys
from pathlib import Path

# Built via concatenation so the script itself never matches raw literal-string greps.
FORBIDDEN_REGEX = re.compile(
    "|".join(
        [
            "mac" + "-mini",
            "/" + "Users" + "/",
            "/" + "Volumes" + "/",
            "schemat" + r"\." + "io",
        ]
    ),
    re.IGNORECASE,
)


def check_tracked_files(repo_root: Path) -> list[str]:
    files = subprocess.check_output(
        ["git", "-C", str(repo_root), "ls-files", "-z"],
    ).split(b"\0")
    hits: list[str] = []
    for raw_name in files:
        if not raw_name:
            continue
        rel = raw_name.decode("utf-8", errors="replace")
        p = repo_root / rel
        if not p.is_file():
            continue
        try:
            data = p.read_bytes()
        except OSError:
            continue
        if b"\0" in data[:8192]:
            continue
        text = data.decode("utf-8", errors="ignore")
        for lineno, line in enumerate(text.splitlines(), start=1):
            if FORBIDDEN_REGEX.search(line):
                hits.append(f"{rel}:{lineno}: {line.strip()}")
    return hits


def main() -> int:
    parser = argparse.ArgumentParser(description="Run repository hygiene and changelog checks")
    parser.add_argument("--repo-root", type=Path, default=Path("."))
    parser.add_argument("--changelog", type=Path, default=Path("CHANGELOG.md"))
    parser.add_argument("--version", default="", help="Optional version to require as top CHANGELOG entry")
    args = parser.parse_args()

    hits = check_tracked_files(args.repo_root)
    if hits:
        print("ERROR: forbidden private/local references found:", file=sys.stderr)
        for h in hits:
            print(f"  {h}", file=sys.stderr)
        return 1

    spec = importlib.util.spec_from_file_location(
        "brm", args.repo_root / "scripts" / "build-release-manifest.py"
    )
    assert spec and spec.loader
    brm = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(brm)

    changelog = args.repo_root / args.changelog if not args.changelog.is_absolute() else args.changelog
    if args.version:
        ver = args.version.lstrip("v")
        try:
            _, summary = brm.extract_changelog_section(changelog, ver, strict_top=True)
        except ValueError as err:
            print(f"ERROR: {err}", file=sys.stderr)
            return 1
        print(f"Hygiene OK (0 hits). CHANGELOG.md top entry matches {ver}: {summary}")
    else:
        top = brm.top_changelog_version(changelog)
        if not top:
            print(f"ERROR: no release heading found in {changelog}", file=sys.stderr)
            return 1
        _, summary = brm.extract_changelog_section(changelog, top, strict_top=True)
        print(f"Hygiene OK (0 hits). CHANGELOG.md top entry: {top} — {summary}")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
