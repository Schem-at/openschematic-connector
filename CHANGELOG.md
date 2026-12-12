# Changelog

All notable changes to OpenSchematic Connector will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [0.1.1] - 2026-12-13

### Fixed
- Fix release build on GitHub macOS Apple Silicon runners; first published release.

## [0.1.0] - 2026-12-12

### Added
- Multi-version Fabric client & server mod for Minecraft `1.21.8`, `1.21.9`, `1.21.10`, `1.21.11`, `26.1`, `26.2`, and `26.3`.
- Paper & Spigot server plugin for Minecraft `1.21.8+` with WorldEdit / FAWE clipboard integration and `/osc` commands.
- GPU-accelerated in-game Schematics, Inspector, Scripts, Upload, and Account & Settings panels powered by `panel-lib-gpui` (with Light & Dark themes and dockable layouts).
- In-game FlowNodes script & node-graph editor (Code, Graph, Inputs, Problems, Reference, and Minecraft-rendered offscreen schematic previews and block/item icons).
- Bundled, SHA-256-verified, sandboxed `flow-runner` subprocess pinned to `Schem-at/FlowNodes` `v0.3.1` with per-target Minecraft version export.
- Litematica client integration (download, auto-place, and export active placements or area selections).
- Cross-platform `openschematic:c` chunked IPC between Fabric clients and Paper/Spigot or Fabric servers.
- RFC 8628 browser device-code login for clients and per-player Trust Page authorization for servers.
- Release manifest (`manifest.json`), `SHA256SUMS.txt`, build provenance attestations, and SHA-256-verified GitHub Release updater with managed-launcher detection and `off` / `notify` / `auto` modes.
