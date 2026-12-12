# OpenSchematic Connector

Browse, load, and share Minecraft builds from [OpenSchematic](https://openschematic.org) without leaving the game.

## For Players (Fabric Client)

- **In-game GPUI Overlay:** Press **J** (or run `/oscc`) to open dockable **Browse**, **Inspector**, **Upload**, and **Account & Settings** panels.
- **Search & Filter:** Filter public, personal, or favorited builds by keyword, kind, hierarchical tag tree, and sort order with live preview thumbnails.
- **Litematica Integration (Optional):** Download `.litematic` files straight into Litematica with optional auto-placement, or export an active placement or area selection to upload.
- **WorldEdit Clipboard IPC (Optional):** When playing on a server (or singleplayer world) with OpenSchematic Connector + WorldEdit/FAWE, load `.schem` builds straight into your WorldEdit clipboard (`//paste`) or upload your current clipboard (`//copy`) — while your personal API token stays strictly on your client.
- **Local File Support:** Download or upload local `.litematic` and `.schem` files even without Litematica or WorldEdit installed.
- **Privacy-First Sign-In:** Link your account with browser device-code login (RFC 8628). Tokens are stored locally with owner-only permissions.

## For Server Owners (Paper / Spigot & Fabric Servers)

- **WorldEdit & FAWE Integration:** Players can search, download into their clipboard (`/osc get <id>`), and upload (`/osc upload <name> <kind>`) builds with fine-grained permissions (`openschematic.use`, `openschematic.download`, `openschematic.upload`, `openschematic.clipboard.ipc`, `openschematic.admin`).
- **Per-Player Authorization:** Supports both `/osc login` and registered server Trust Page grants (`/trust/<code>`) so every upload happens under the player's own OpenSchematic account.
- **Cross-Platform Client IPC:** Fabric clients seamlessly communicate with Paper, Spigot, and Fabric servers over the `openschematic:c` plugin channel.
- **Safe Update Notifications:** Checks official GitHub Releases for compatible updates with SHA-256 verification and configurable `off` / `notify` / `auto` modes.

## Requirements

- **Fabric (`1.21.8`–`1.21.11`, `26.1`–`26.3`):** Requires [Fabric API](https://modrinth.com/mod/fabric-api) and [Fabric Language Kotlin](https://modrinth.com/mod/fabric-language-kotlin). Optional: [Litematica](https://modrinth.com/mod/litematica), [WorldEdit](https://modrinth.com/mod/worldedit). (`panel-lib-gpui` is bundled jar-in-jar on the client and safely skipped on dedicated servers.)
- **Paper / Spigot (`1.21.8+`):** No required dependencies. Optional: [WorldEdit](https://modrinth.com/plugin/worldedit) or [FastAsyncWorldEdit](https://modrinth.com/plugin/fastasyncworldedit).

## Network & External Interaction Disclosures

- Connects to `https://openschematic.org` (or your configured instance URL) when you browse, download, upload, favorite, or sign in.
- Optionally checks `https://github.com/Schem-at/openschematic-connector/releases/latest/download/manifest.json` for release update notifications (configurable to `off` in settings/config; managed launchers like Modrinth App and Prism Launcher are detected automatically so the mod never conflicts with launcher updates).
- Source code and reproducible release builds are open source under the MIT License at [github.com/Schem-at/openschematic-connector](https://github.com/Schem-at/openschematic-connector).
