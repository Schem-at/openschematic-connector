#!/usr/bin/env python3
"""Publishes release JARs described by manifest.json to Modrinth v2 API.

Safe no-op when MODRINTH_TOKEN or MODRINTH_PROJECT_ID is not configured, so the release
workflow succeeds cleanly until the owner creates the Modrinth project and adds its secrets.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import urllib.error
import urllib.request
import uuid
from pathlib import Path


def encode_multipart(fields: dict[str, str], files: list[tuple[str, str, bytes, str]]) -> tuple[bytes, str]:
    boundary = f"----OpenSchematicModrinth{uuid.uuid4().hex}"
    parts: list[bytes] = []
    for name, value in fields.items():
        parts.append(
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="{name}"\r\n'
            f"Content-Type: application/json\r\n\r\n"
            f"{value}\r\n".encode("utf-8")
        )
    for field_name, filename, content, content_type in files:
        parts.append(
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="{field_name}"; filename="{filename}"\r\n'
            f"Content-Type: {content_type}\r\n\r\n".encode("utf-8")
            + content
            + b"\r\n"
        )
    parts.append(f"--{boundary}--\r\n".encode("utf-8"))
    return b"".join(parts), f"multipart/form-data; boundary={boundary}"


def main() -> int:
    parser = argparse.ArgumentParser(description="Publish OpenSchematic Connector jars to Modrinth")
    parser.add_argument("--manifest", required=True, type=Path, help="Path to generated manifest.json")
    parser.add_argument("--project-meta", default=Path("docs/modrinth/project.json"), type=Path)
    parser.add_argument("--release-notes", type=Path, default=None)
    parser.add_argument("--api-base", default="https://api.modrinth.com/v2")
    parser.add_argument("--dry-run", action="store_true", help="Print payloads without sending HTTP requests")
    args = parser.parse_args()

    token = os.environ.get("MODRINTH_TOKEN", "").strip()
    project_id = os.environ.get("MODRINTH_PROJECT_ID", "").strip()
    if not args.dry_run and (not token or not project_id):
        print("MODRINTH_TOKEN or MODRINTH_PROJECT_ID is not set; skipping Modrinth upload.")
        return 0

    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    project_meta = json.loads(args.project_meta.read_text(encoding="utf-8"))
    version = manifest["version"]
    release_type = "beta" if "-" in version else "release"
    changelog = (
        args.release_notes.read_text(encoding="utf-8").strip()
        if args.release_notes and args.release_notes.is_file()
        else (manifest.get("changelog_summary") or f"Release v{version}")
    )

    deps_by_loader = project_meta.get("dependencies", {})
    assets_dir = args.manifest.parent

    for artifact in manifest.get("artifacts", []):
        loader = artifact["loader"]
        loaders = artifact.get("compatible_loaders") or [loader]
        game_versions = artifact["minecraft_versions"]
        filename = artifact["filename"]
        jar_path = assets_dir / filename
        if not jar_path.is_file():
            print(f"ERROR: artifact file missing: {jar_path}", file=sys.stderr)
            return 1

        raw_deps = deps_by_loader.get(loader, [])
        dependencies = [
            {"project_id": d["project_id"], "dependency_type": d["dependency_type"]}
            for d in raw_deps
        ]

        if loader == "fabric":
            mc = game_versions[0]
            version_number = f"{version}+mc{mc}-fabric"
            name = f"OpenSchematic Connector {version} (Fabric {mc})"
        else:
            version_number = f"{version}+paper"
            name = f"OpenSchematic Connector {version} (Paper/Spigot)"

        payload = {
            "name": name,
            "version_number": version_number,
            "changelog": changelog,
            "dependencies": dependencies,
            "game_versions": game_versions,
            "version_type": release_type,
            "loaders": loaders,
            "featured": False,
            "project_id": project_id or "<MODRINTH_PROJECT_ID>",
            "file_parts": ["file"],
            "primary_file": "file",
        }

        if args.dry_run:
            print(f"[DRY-RUN] Would upload {filename} -> {json.dumps(payload)}")
            continue

        body, content_type = encode_multipart(
            fields={"data": json.dumps(payload)},
            files=[("file", filename, jar_path.read_bytes(), "application/java-archive")],
        )
        req = urllib.request.Request(
            f"{args.api_base.rstrip('/')}/version",
            data=body,
            method="POST",
            headers={
                "Authorization": token,
                "Content-Type": content_type,
                "User-Agent": f"Schem-at/openschematic-connector/{version} (release-ci)",
            },
        )
        try:
            with urllib.request.urlopen(req, timeout=60) as resp:
                created = json.loads(resp.read().decode("utf-8"))
                print(f"Published {filename} -> Modrinth version {created.get('id')} ({version_number})")
        except urllib.error.HTTPError as e:
            err_body = e.read().decode("utf-8", errors="replace")
            print(f"ERROR publishing {filename}: HTTP {e.code} {err_body}", file=sys.stderr)
            return 1

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
