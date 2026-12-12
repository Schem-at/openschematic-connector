# panel-host

OpenSchematic's native host for panel-lib-gpui: panel-lib's `panel_host` plus FlowNodes' editor views, built as one
library (`openschematic_host`). `fabric.mod.json` names it (`"panel-lib-gpui:native-host": "openschematic_host"`), and
panel-lib loads it in place of its own when the jar has `natives/<platform>/<library>`; otherwise panel-lib logs an
error and uses its own host, so the Script editor's code view is missing but everything else works.

Views (see `src/lib.rs` for props and events):

- `flow.code`: FlowCodeEditorView for one script. Kotlin: `ui.nativeView("code", "flow.code", props) { name, data -> }`
  with `api.nativeViewKinds()` to check it is there. Events `change`, `save` (with the source), `run`.

Build: `./build-dist.sh` on each platform (Linux, macOS arm64/x86_64, Windows under Git Bash), copy the `dist/` trees
together, then build the mod. Dev: `-Dpanellib.gpui.nativeHost=<path to the built library>` loads a host without packing it.

Needs, as sibling checkouts of this repository until they are published:
`../panel-lib-gpui` (branch gpui-pre, panel-lib-gpui 0.4.0-dev.3 or later) and `../FlowNodes` (branch studio-ui-openschematic).
The panel-lib-gpui Kotlin version the mod builds against must match the panel_host source this is built from
(the host ABI is checked at load; a mismatch falls back to panel-lib's own host).
