# OpenSchematic Connector

Multi-platform, multi-version Minecraft mod and server plugin for [OpenSchematic](https://openschematic.org).

Browse, download, and upload Minecraft schematics directly from inside the game using GPU-accelerated panels ([panel-lib-gpui](https://github.com/Schem-at/panel-lib-gpui)), with first-class Litematica and WorldEdit/FAWE integration and cross-platform client–server IPC.

## Supported Platforms & Versions

| Platform | Minecraft Versions | Minimum Java | Notes |
| --- | --- | --- | --- |
| **Fabric** (Client & Dedicated Server) | `1.21.8`, `1.21.9`, `1.21.10`, `1.21.11`, `26.1`, `26.2`, `26.3` | Java 21 (`1.21.x`), Java 25 (`26.x`) | Separate jar per Minecraft version (managed via Stonecutter) |
| **Paper / Spigot** (Server Plugin) | `1.21.8+` | Java 21 | Single shaded plugin jar (`openschematic-connector-paper-spigot-<version>.jar`) |

### Dependencies

| Dependency | Fabric Client | Fabric Server | Paper / Spigot |
| --- | --- | --- | --- |
| **Fabric Loader** `>=0.16.0` | Required | Required | — |
| **Fabric API** | Required | Required | — |
| **Fabric Language Kotlin** `>=1.13.12` | Required | Required | — |
| **panel-lib-gpui** | Bundled (jar-in-jar) | Ignored (client-only) | — |
| **Litematica** (+ MaLiLib) | Optional | — | — |
| **WorldEdit** or **FAWE** | Optional (singleplayer) | Optional | Optional |

## Features

- **In-game GPUI overlay (Fabric client):** Press **J** (or run `/oscc`) to open dockable Browse, Inspector, Upload, and Account panels with live preview thumbnails, tag-tree filtering, search, sorting, and favorites.
- **Litematica integration:** Download `.litematic` files directly into Litematica with optional auto-placement, and export active placements or area selections for upload.
- **WorldEdit / FAWE integration:** Download `.schem` builds directly into your WorldEdit clipboard (`//paste`) and upload directly from your clipboard (`//copy`).
- **Cross-platform Client ↔ Server IPC (`openschematic:c`):** Works between a Fabric client and either a **Paper/Spigot** or **Fabric** server. Personal OpenSchematic API tokens never leave the client over IPC.
- **Account privacy & safety:** Browser device-code sign-in (RFC 8628) for clients and per-player Trust Page grants for servers (`osc_...` tokens stored locally with `0600` permissions on POSIX).
- **Safe release updates:** Checks official GitHub Releases (`manifest.json`) over HTTPS with SHA-256 verification, strict loader + Minecraft version matching, downgrade prevention, managed-launcher detection, and `off` / `notify` / `auto` modes.
- **Local Flow runner (`native/flow-runner`):** Subprocess sandbox powered by [FlowNodes](https://github.com/Schem-at/FlowNodes) `flow-engine` (`v0.2.0`) for running Format 3 procedural build graphs locally.

## Installation

### Fabric Client / Fabric Server
1. Install **Fabric Loader**, **Fabric API**, and **Fabric Language Kotlin** for your Minecraft version.
2. Optionally install **Litematica** (client) and/or **WorldEdit** (server or singleplayer).
3. Download `openschematic-connector-fabric-mc<version>-<release>.jar` from the [GitHub Releases](https://github.com/Schem-at/openschematic-connector/releases) page (or Modrinth once published) and drop it into `mods/`.
4. Launch the game and press **J** or run `/oscc` (or `/osc` on a server).

### Paper / Spigot Server
1. Optionally install **WorldEdit** or **FastAsyncWorldEdit (FAWE)**.
2. Download `openschematic-connector-paper-spigot-<release>.jar` from [GitHub Releases](https://github.com/Schem-at/openschematic-connector/releases) and place it in `plugins/`.
3. Restart the server. Configure `plugins/OpenSchematicConnector/config.yml` as needed and use `/osc`.

## Configuration & Development URLs

By default, all builds connect to `https://openschematic.org`. To point at a self-hosted or local development instance:
- **Fabric client:** Set the URL in the **Account & Settings** panel, edit `config/openschematic_connector/config.json`, or pass `-Dopenschematic.baseUrl=https://your-host` / `OPENSCHEMATIC_BASE_URL`.
- **Fabric server:** Edit `config/openschematic_connector/server.properties` (`base_url=...`).
- **Paper / Spigot:** Edit `plugins/OpenSchematicConnector/config.yml` (`base-url: ...`).

## Building from Source

### Prerequisites
- **JDK 21** (for `:core`, `:bukkit`, and Fabric `1.21.8`–`1.21.11`) and **JDK 25** (for Fabric `26.1`–`26.3`; Gradle's Foojay resolver can auto-provision JDK 25).
- **Rust stable** (optional, only required to build `native/flow-runner` or `panel-lib-gpui`'s native host).
- **Local `panel-lib-gpui` artifact** (until `panel-lib-gpui` is published to a public Maven repository):
  ```sh
  git clone https://github.com/Schem-at/panel-lib-gpui.git
  cd panel-lib-gpui/fabric
  ./gradlew publishAllToMavenLocal
  ```

### Build & Test Commands
```sh
# Run unit & integration tests
./gradlew :core:test :bukkit:test :fabric:1.21.11:test

# Build Paper/Spigot plugin + all 7 Fabric Minecraft jars into build/libs/<version>/
./gradlew :bukkit:buildAndCollect :fabric:buildAllVersions

# Build the native flow-runner helper (uses public Schem-at/FlowNodes v0.2.0)
(cd native/flow-runner && cargo build --release)

# Generate release manifest.json and SHA256SUMS.txt from build/libs/<version>/
python3 scripts/build-release-manifest.py --version 0.1.0 --input-dir build/libs/0.1.0 --output-dir build/release/0.1.0

# Run active Fabric dev client (default 1.21.11; press J for GPUI overlay)
./gradlew :fabric:runClient

# Run local Paper dev server with WorldEdit
./gradlew :bukkit:runServer
```

## License

MIT — see [LICENSE](LICENSE).
