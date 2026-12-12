#!/usr/bin/env python3
"""Builds the machine-readable release manifest.json, SHA256SUMS.txt, and RELEASE_NOTES.md.

Consumed by:
- The OpenSchematic website `/mod` page (`Connector/Show`): reads `version`, `published_at`,
  `notes`, `files[]`, and `requires[]`.
- The in-game OpenSchematic Connector updater (`ReleaseUpdater`): reads `schema_version`,
  `version`, `tag`, `published_at`, `release_url`, `checksums_url`, `changelog_summary`,
  `artifacts[]`, and `natives[]`.
- `scripts/publish-modrinth.py`: reads `version`, `artifacts[]`, and `RELEASE_NOTES.md`.
"""

from __future__ import annotations

import argparse
import datetime
import gzip
import hashlib
import json
import re
import shutil
import sys
from pathlib import Path

REPO = "Schem-at/openschematic-connector"
FABRIC_RE = re.compile(r"^openschematic-connector-fabric-mc([0-9]+(?:\.[0-9]+){1,2})-(.+)\.jar$")
PAPER_RE = re.compile(r"^openschematic-connector-paper-spigot-(.+)\.jar$")
NATIVE_RE = re.compile(r"^flow-runner-([a-z0-9_-]+)(?:\.exe)?\.gz$")
CHANGELOG_HEADING_RE = re.compile(r"^##\s+\[?v?([0-9A-Za-z._-]+)\]?[^\n]*$", re.M)

SUPPORTED_PAPER_VERSIONS = ["1.21.8", "1.21.9", "1.21.10", "1.21.11", "26.1", "26.2", "26.3"]


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def sha256_gzip_uncompressed(path: Path) -> str:
    h = hashlib.sha256()
    with gzip.open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def parse_gradle_properties(path: Path) -> dict[str, str]:
    props: dict[str, str] = {}
    if not path.is_file():
        return props
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        props[k.strip()] = v.strip()
    return props


def top_changelog_version(changelog_path: Path) -> str | None:
    if not changelog_path.is_file():
        return None
    text = changelog_path.read_text(encoding="utf-8")
    for m in CHANGELOG_HEADING_RE.finditer(text):
        ver = m.group(1).strip()
        if ver.lower() == "unreleased":
            continue
        return ver
    return None


def extract_changelog_section(
    changelog_path: Path, version: str, strict_top: bool = False
) -> tuple[str, str]:
    """Return (full_markdown_section, single_line_summary) for [version] from CHANGELOG.md."""
    if not changelog_path.is_file():
        if strict_top:
            raise ValueError(f"CHANGELOG.md not found at {changelog_path}")
        return (f"Release v{version}", f"Release v{version}")

    if strict_top:
        top = top_changelog_version(changelog_path)
        if top is None:
            raise ValueError(f"No release heading (e.g. '## [{version}]') found in {changelog_path}")
        if top != version:
            raise ValueError(
                f"Tag version '{version}' does not match top CHANGELOG.md entry '{top}'"
            )

    text = changelog_path.read_text(encoding="utf-8")
    pattern = re.compile(
        rf"^##\s+\[?v?{re.escape(version)}\]?[^\n]*\n(.*?)(?=^##\s+|\Z)", re.M | re.S
    )
    m = pattern.search(text)
    if not m:
        if strict_top:
            raise ValueError(f"Section for version '{version}' not found in {changelog_path}")
        return (f"Release v{version}", f"Release v{version}")

    section = m.group(1).strip()
    if strict_top and not section:
        raise ValueError(f"CHANGELOG.md section for version '{version}' is empty")

    bullets = [
        line.lstrip("-* ").strip()
        for line in section.splitlines()
        if line.strip().startswith(("-", "*"))
    ]
    summary = bullets[0] if bullets else f"Release v{version}"
    if len(summary) > 180:
        summary = summary[:177].rstrip() + "..."
    return (section, summary)


def java_min_for_mc(mc_version: str) -> int:
    major = int(mc_version.split(".")[0])
    return 25 if major >= 26 else 21


def mc_sort_key(mc_version: str) -> tuple[int, ...]:
    return tuple(int(p) for p in mc_version.split("."))


def build_requires(gradle_props: dict[str, str]) -> list[dict[str, object]]:
    loader_min = gradle_props.get("deps.fabric_loader_min", "0.16.0")
    flk_min = gradle_props.get("deps.flk_min", "1.13.12")
    plugin_min = gradle_props.get("bukkit_min_version", SUPPORTED_PAPER_VERSIONS[0])
    return [
        {
            "name": "Fabric Loader",
            "min": loader_min,
            "required": True,
            "side": "both",
            "loader": "fabric",
        },
        {
            "name": "Fabric API",
            "required": True,
            "side": "both",
            "loader": "fabric",
        },
        {
            "name": "Fabric Language Kotlin",
            "min": flk_min,
            "required": True,
            "side": "both",
            "loader": "fabric",
        },
        {
            "name": "Litematica",
            "required": False,
            "side": "client",
            "loader": "fabric",
        },
        {
            "name": "MaLiLib",
            "required": False,
            "side": "client",
            "loader": "fabric",
        },
        {
            "name": "WorldEdit or FastAsyncWorldEdit",
            "required": False,
            "side": "both",
            "loader": "both",
        },
        {
            "name": "Paper or Spigot",
            "min": plugin_min,
            "required": True,
            "side": "server",
            "loader": "plugin",
        },
    ]


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Generate release manifest.json, SHA256SUMS.txt, and RELEASE_NOTES.md"
    )
    parser.add_argument("--version", required=True, help="Release semantic version (without leading v)")
    parser.add_argument("--input-dir", required=True, type=Path, help="Directory containing built JARs")
    parser.add_argument("--natives-dir", type=Path, default=None, help="Optional directory containing flow-runner-*.gz")
    parser.add_argument("--output-dir", required=True, type=Path, help="Directory to write release assets + manifest.json")
    parser.add_argument("--changelog", type=Path, default=Path("CHANGELOG.md"), help="Path to CHANGELOG.md")
    parser.add_argument("--gradle-properties", type=Path, default=Path("gradle.properties"), help="Path to gradle.properties")
    parser.add_argument("--engine-tag", default="v0.3.1", help="Pinned FlowNodes tag for flow-runner")
    parser.add_argument("--repo", default=REPO, help="GitHub owner/repo")
    parser.add_argument(
        "--verify-changelog-top",
        action="store_true",
        help="Fail loudly if --version does not match the top entry in CHANGELOG.md",
    )
    parser.add_argument(
        "--expected-jars",
        type=int,
        default=0,
        help="If > 0, fail if the number of recognized JAR artifacts differs",
    )
    parser.add_argument(
        "--expected-natives",
        type=int,
        default=0,
        help="If > 0, fail if the number of recognized flow-runner native assets differs",
    )
    args = parser.parse_args()

    version = args.version.lstrip("v")
    tag = f"v{version}"
    download_base = f"https://github.com/{args.repo}/releases/download/{tag}"

    try:
        notes_md, summary = extract_changelog_section(
            args.changelog, version, strict_top=args.verify_changelog_top
        )
    except ValueError as err:
        print(f"ERROR: {err}", file=sys.stderr)
        return 1

    if not args.input_dir.is_dir():
        print(f"ERROR: input directory not found: {args.input_dir}", file=sys.stderr)
        return 1

    args.output_dir.mkdir(parents=True, exist_ok=True)
    artifacts: list[dict[str, object]] = []
    files: list[dict[str, object]] = []
    natives: list[dict[str, object]] = []
    checksum_entries: list[tuple[str, str]] = []

    for src in sorted(args.input_dir.iterdir()):
        if not src.is_file() or not src.name.endswith(".jar"):
            continue
        dest = args.output_dir / src.name
        if src.resolve() != dest.resolve():
            shutil.copy2(src, dest)
        digest = sha256_file(dest)
        size = dest.stat().st_size
        checksum_entries.append((digest, dest.name))

        fm = FABRIC_RE.match(dest.name)
        pm = PAPER_RE.match(dest.name)
        if fm:
            mc = fm.group(1)
            jar_ver = fm.group(2)
            if jar_ver != version:
                print(
                    f"ERROR: JAR version mismatch in {dest.name} (expected {version}, got {jar_ver})",
                    file=sys.stderr,
                )
                return 1
            java_ver = java_min_for_mc(mc)
            url = f"{download_base}/{dest.name}"
            artifacts.append(
                {
                    "id": f"fabric-{mc}",
                    "loader": "fabric",
                    "compatible_loaders": ["fabric"],
                    "side": "both",
                    "minecraft_versions": [mc],
                    "minecraft_min": mc,
                    "minecraft_max": mc,
                    "java_min": java_ver,
                    "filename": dest.name,
                    "url": url,
                    "sha256": digest,
                    "size_bytes": size,
                }
            )
            files.append(
                {
                    "loader": "fabric",
                    "minecraft": [mc],
                    "java": java_ver,
                    "name": dest.name,
                    "url": url,
                    "size": size,
                    "sha256": digest,
                }
            )
        elif pm:
            jar_ver = pm.group(1)
            if jar_ver != version:
                print(
                    f"ERROR: JAR version mismatch in {dest.name} (expected {version}, got {jar_ver})",
                    file=sys.stderr,
                )
                return 1
            url = f"{download_base}/{dest.name}"
            artifacts.append(
                {
                    "id": "paper-spigot",
                    "loader": "paper",
                    "compatible_loaders": ["paper", "spigot", "purpur"],
                    "side": "server",
                    "minecraft_versions": SUPPORTED_PAPER_VERSIONS,
                    "minecraft_min": SUPPORTED_PAPER_VERSIONS[0],
                    "minecraft_max": None,
                    "java_min": 21,
                    "filename": dest.name,
                    "url": url,
                    "sha256": digest,
                    "size_bytes": size,
                }
            )
            files.append(
                {
                    "loader": "plugin",
                    "compatible_loaders": ["paper", "spigot", "purpur"],
                    "minecraft": SUPPORTED_PAPER_VERSIONS,
                    "minecraft_min": SUPPORTED_PAPER_VERSIONS[0],
                    "java": 21,
                    "name": dest.name,
                    "url": url,
                    "size": size,
                    "sha256": digest,
                }
            )
        else:
            print(f"Skipping unrecognized jar: {dest.name}", file=sys.stderr)

    artifacts.sort(
        key=lambda a: (
            0 if a["loader"] == "fabric" else 1,
            mc_sort_key(str(a["minecraft_min"])) if a["minecraft_min"] else (0,),
        )
    )
    files.sort(
        key=lambda f: (
            0 if f["loader"] == "fabric" else 1,
            mc_sort_key(str(f["minecraft"][0])) if f["minecraft"] else (0,),
        )
    )

    if args.natives_dir and args.natives_dir.is_dir():
        for src in sorted(args.natives_dir.rglob("*.gz")):
            if not src.is_file():
                continue
            nm = NATIVE_RE.match(src.name)
            if not nm:
                continue
            platform = nm.group(1)
            dest = args.output_dir / src.name
            if src.resolve() != dest.resolve():
                shutil.copy2(src, dest)
            digest = sha256_file(dest)
            uncompressed = sha256_gzip_uncompressed(dest)
            size = dest.stat().st_size
            checksum_entries.append((digest, dest.name))
            natives.append(
                {
                    "id": f"flow-runner-{platform}",
                    "tool": "flow-runner",
                    "engine_tag": args.engine_tag,
                    "platform": platform,
                    "filename": dest.name,
                    "url": f"{download_base}/{dest.name}",
                    "sha256": digest,
                    "uncompressed_sha256": uncompressed,
                    "size_bytes": size,
                }
            )

    if not artifacts:
        print("ERROR: no recognized artifacts found in input-dir", file=sys.stderr)
        return 1
    if args.expected_jars > 0 and len(artifacts) != args.expected_jars:
        print(
            f"ERROR: expected {args.expected_jars} JAR artifacts, found {len(artifacts)}",
            file=sys.stderr,
        )
        return 1
    if args.expected_natives > 0 and len(natives) != args.expected_natives:
        print(
            f"ERROR: expected {args.expected_natives} native artifacts, found {len(natives)}",
            file=sys.stderr,
        )
        return 1

    gradle_props = parse_gradle_properties(args.gradle_properties)
    requires = build_requires(gradle_props)

    published_at = (
        datetime.datetime.now(datetime.timezone.utc)
        .replace(microsecond=0)
        .isoformat()
        .replace("+00:00", "Z")
    )

    manifest = {
        "schema_version": 1,
        "version": version,
        "tag": tag,
        "published_at": published_at,
        "release_url": f"https://github.com/{args.repo}/releases/tag/{tag}",
        "checksums_url": f"{download_base}/SHA256SUMS.txt",
        "changelog_summary": summary,
        "notes": notes_md,
        "files": files,
        "requires": requires,
        "artifacts": artifacts,
        "natives": natives,
    }

    manifest_path = args.output_dir / "manifest.json"
    manifest_text = json.dumps(manifest, indent=2) + "\n"
    manifest_path.write_text(manifest_text, encoding="utf-8")

    # Include manifest.json in SHA256SUMS.txt as well
    checksum_entries.append((sha256_file(manifest_path), manifest_path.name))
    checksum_entries.sort(key=lambda pair: pair[1])
    sums_path = args.output_dir / "SHA256SUMS.txt"
    sums_path.write_text(
        "".join(f"{digest}  {name}\n" for digest, name in checksum_entries),
        encoding="utf-8",
    )

    notes_path = args.output_dir / "RELEASE_NOTES.md"
    notes_path.write_text(notes_md + "\n", encoding="utf-8")

    print(
        f"Generated {manifest_path} ({len(files)} files / {len(artifacts)} artifacts, "
        f"{len(natives)} natives, {len(requires)} requirements) and {sums_path}."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
