# flow-runner

Runs one Format 3 flow and exits. The site starts one process per run, so a script that hangs,
crashes or runs out of memory takes only that process with it.

```sh
cd flow-runner && cargo build --release
echo '{"document": <flow>, "inputs": {}, "timeout_ms": 5000, "max_memory_mb": 256}' \
  | target/release/flow-runner /some/empty/directory
```

It reads the request from standard input and writes one line of JSON to standard output:
`{ "ok": true, "outputs": [...], "stats": {...}, "logs": [...], "validation_issues": [...] }` or
`{ "ok": false, "error": "...", "error_code": "...", "node_id": "...", "validation_issues": [...] }`.
It exits 0 either way; anything else means it crashed.

`error_code` is the engine's: `timeout`, `cancelled`, `memory_limit`, `output_too_large`,
`validation_error`, `script_error`, `compile_error`, `cycle_detected`, `limit_exceeded`,
`asset_error`, `export_error`, `invalid_graph`; or `invalid_request` when the request itself is
wrong. `"schematic_format": "litematic"` in the request writes schematic outputs as `.litematic`
instead of `.schem`.

Each output is `{ name, kind: "value", value }` or, for a schematic, an image or another file,
`{ name, kind: "schematic" | "image" | "file", file, format, bytes, summary }` with the file
written into the directory given as the argument. Files are named by position (`output-0.schem`),
never by the flow.

`timeout_ms` is one deadline for the whole run, and the engine caps what a script can make it
allocate (2 million blocks a build, 4096 x 4096 grid cells, 128 MiB of engine memory, 5000 node
executions). The caller should still stop the process itself a little after the deadline: that is
the limit that holds if the engine has a bug.

A file input is given inside `inputs` as `{ "name": "a.png", "base64": "...", "mimeType": "image/png" }`.
With `"trace": true` the answer also has `trace`: per node id, `{ node_id, node_type, label, status,
ms, cached, native_fast_path, value?, error? }`. `value` is a summary of what the node produced, capped at 16 KiB. The engine is
[FlowNodes](https://github.com/Schem-at/FlowNodes) `flow-engine`, pinned to a release in
`Cargo.toml`.
