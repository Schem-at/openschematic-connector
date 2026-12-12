#!/usr/bin/env python3
"""Verifies built release JARs before publishing.

Checks:
1. Every expected Fabric MC version JAR and the Paper/Spigot JAR exist.
2. Zero Mojang/Minecraft assets or classes are bundled in any JAR.
3. Each JAR has a valid descriptor (`fabric.mod.json` or `plugin.yml`) matching --version.
4. Optionally verifies all expected bundled `flow-runner` and `panel-host` native binaries exist.
"""

from __future__ import annotations

import argparse
import json
import sys
import zipfile
from pathlib import Path

EXPECTED_FABRIC_VERSIONS = ["1.21.8", "1.21.9", "1.21.10", "1.21.11", "26.1", "26.2", "26.3"]
FABRIC_FLOW_RUNNERS = [
    "natives/flow-runner/linux-x86_64/flow-runner.gz",
    "natives/flow-runner/macos-aarch64/flow-runner.gz",
    "natives/flow-runner/macos-x86_64/flow-runner.gz",
    "natives/flow-runner/windows-x86_64/flow-runner.exe.gz",
    "natives/flow-runner/SHA256SUMS.txt",
]
PAPER_FLOW_RUNNERS = [
    "natives/flow-runner/linux-x86_64/flow-runner.gz",
    "natives/flow-runner/linux-aarch64/flow-runner.gz",
    "natives/flow-runner/macos-aarch64/flow-runner.gz",
    "natives/flow-runner/windows-x86_64/flow-runner.exe.gz",
    "natives/flow-runner/SHA256SUMS.txt",
]
FABRIC_PANEL_HOSTS = [
    "natives/linux-x86_64/libopenschematic_host.so",
    "natives/macos-aarch64/libopenschematic_host.dylib",
    "natives/macos-x86_64/libopenschematic_host.dylib",
    "natives/windows-x86_64/openschematic_host.dll",
]
FORBIDDEN_PREFIXES = (
    "assets/minecraft/",
    "data/minecraft/",
    "com/mojang/",
    "net/minecraft/",
)


def check_forbidden(jar_path: Path, names: set[str]) -> list[str]:
    bad = [n for n in sorted(names) if n.startswith(FORBIDDEN_PREFIXES)]
    if bad:
        return [f"{jar_path.name}: forbidden Mojang/Minecraft entries found: {bad[:5]}"]
    return []


def verify_fabric_jar(
    jar_path: Path, version: str, require_runners: bool, require_hosts: bool
) -> list[str]:
    errors: list[str] = []
    if not jar_path.is_file():
        return [f"Missing Fabric JAR: {jar_path.name}"]

    with zipfile.ZipFile(jar_path, "r") as zf:
        names = set(zf.namelist())
        errors.extend(check_forbidden(jar_path, names))

        if "fabric.mod.json" not in names:
            errors.append(f"{jar_path.name}: missing fabric.mod.json")
        else:
            meta = json.loads(zf.read("fabric.mod.json").decode("utf-8"))
            if meta.get("version") != version:
                errors.append(
                    f"{jar_path.name}: fabric.mod.json version={meta.get('version')!r}, expected {version!r}"
                )

        if require_runners:
            for entry in FABRIC_FLOW_RUNNERS:
                if entry not in names:
                    errors.append(f"{jar_path.name}: missing bundled flow-runner {entry}")

        if require_hosts:
            for entry in FABRIC_PANEL_HOSTS:
                if entry not in names:
                    errors.append(f"{jar_path.name}: missing bundled panel-host {entry}")

    return errors


def verify_paper_jar(jar_path: Path, version: str, require_runners: bool) -> list[str]:
    errors: list[str] = []
    if not jar_path.is_file():
        return [f"Missing Paper/Spigot JAR: {jar_path.name}"]

    with zipfile.ZipFile(jar_path, "r") as zf:
        names = set(zf.namelist())
        errors.extend(check_forbidden(jar_path, names))

        if "plugin.yml" not in names:
            errors.append(f"{jar_path.name}: missing plugin.yml")
        else:
            yml = zf.read("plugin.yml").decode("utf-8")
            if f"version: {version}" not in yml and f"version: '{version}'" not in yml:
                errors.append(f"{jar_path.name}: plugin.yml does not declare version {version}")

        if require_runners:
            for entry in PAPER_FLOW_RUNNERS:
                if entry not in names:
                    errors.append(f"{jar_path.name}: missing bundled flow-runner {entry}")

    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify built connector release JARs")
    parser.add_argument("--version", required=True, help="Expected release version (without leading v)")
    parser.add_argument("--jars-dir", required=True, type=Path, help="Directory containing built JARs")
    parser.add_argument("--require-flow-runners", action="store_true")
    parser.add_argument("--require-panel-hosts", action="store_true")
    args = parser.parse_args()

    version = args.version.lstrip("v")
    errors: list[str] = []

    for mc in EXPECTED_FABRIC_VERSIONS:
        jar = args.jars_dir / f"openschematic-connector-fabric-mc{mc}-{version}.jar"
        errors.extend(
            verify_fabric_jar(jar, version, args.require_flow_runners, args.require_panel_hosts)
        )

    paper_jar = args.jars_dir / f"openschematic-connector-paper-spigot-{version}.jar"
    errors.extend(verify_paper_jar(paper_jar, version, args.require_flow_runners))

    if errors:
        for e in errors:
            print(f"ERROR: {e}", file=sys.stderr)
        return 1

    print(
        f"Verified {len(EXPECTED_FABRIC_VERSIONS)} Fabric JARs + 1 Paper JAR in {args.jars_dir} "
        f"(zero Mojang assets, version={version}, runners={args.require_flow_runners}, hosts={args.require_panel_hosts})."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
