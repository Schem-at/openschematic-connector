//! Runs one Format 3 flow per process for OpenSchematic Connector, with OS memory/CPU caps,
//! `--version` startup probe, `--inspect` input-interface extraction, and `flow-api-spec` generators.
//!
//! Usage:
//! - `flow-runner --version`        -> prints JSON version/platform probe and exits 0
//! - `flow-runner --inspect`        -> reads Format 3 JSON from stdin, prints normalized inputs JSON
//! - `flow-runner --emit-dts`       -> prints `openschematic-flow.d.ts` generated from `flow-api-spec`
//! - `flow-runner --emit-reference` -> prints `REFERENCE.md` generated from `flow-api-spec`
//! - `flow-runner <output dir>`     -> reads run request JSON from stdin, writes artifacts to `<output dir>`,
//!   prints one line of JSON to stdout

mod codegen;
mod limits;

use std::io::Read;
use std::path::Path;

use flow_engine::{
    EngineOptions, FlowDocument, FlowEngine, FlowError, FlowValue, doc::extract_script_contract,
    export_value_for_data_version,
};
use serde::Deserialize;
use serde_json::{Map, Value, json};

const RUNNER_VERSION: &str = env!("CARGO_PKG_VERSION");
const FLOW_ENGINE_REV: &str = "v0.3.1";

#[derive(Deserialize)]
struct Request {
    document: Value,
    #[serde(default)]
    inputs: Map<String, Value>,
    timeout_ms: Option<u64>,
    max_memory_mb: Option<usize>,
    max_blocks: Option<usize>,
    max_threads: Option<usize>,
    /// Whether to report what each node did: an editor asks for it, a plain run does not.
    #[serde(default)]
    trace: bool,
    /// `schem` (the default), `litematic`, or `mcstructure`: the file a schematic output is written as.
    schematic_format: Option<String>,
    /// Target Minecraft data version (e.g. 4671 for 1.21.11) converted via FlowNodes v0.3.0 target export.
    #[serde(default)]
    data_version: Option<i32>,
    /// Optional Minecraft Java release string (e.g. "1.21.11") when an integer data_version is not supplied.
    #[serde(default)]
    target_mc_version: Option<String>,
}

fn main() {
    let first_arg = std::env::args().nth(1);
    match first_arg.as_deref() {
        Some("--version") => {
            println!(
                "{}",
                json!({
                    "ok": true,
                    "runner_version": RUNNER_VERSION,
                    "flow_engine_rev": FLOW_ENGINE_REV,
                    "os": std::env::consts::OS,
                    "arch": std::env::consts::ARCH,
                })
            );
            return;
        }
        Some("--emit-dts") => {
            print!("{}", codegen::emit_dts());
            return;
        }
        Some("--emit-reference") => {
            print!("{}", codegen::emit_reference());
            return;
        }
        Some("--inspect") => {
            let answer = match inspect() {
                Ok(v) => v,
                Err(v) => v,
            };
            println!("{answer}");
            return;
        }
        Some("--wrap-ts") => {
            let name = std::env::args().nth(2).unwrap_or_else(|| "Local Script".to_owned());
            let answer = match wrap_ts(&name) {
                Ok(v) => v,
                Err(v) => v,
            };
            println!("{answer}");
            return;
        }
        _ => {}
    }

    let answer = match run() {
        Ok(answer) => answer,
        Err(failure) => failure,
    };

    println!("{answer}");
}

/// The answer for a failure that is not the engine's own: a bad request, or a file we could not write.
fn refuse(code: &str, error: impl std::fmt::Display) -> Value {
    json!({ "ok": false, "error": error.to_string(), "error_code": code })
}

fn failed(error: FlowError) -> Value {
    json!({
        "ok": false,
        "error": error.message,
        "error_code": error.code,
        "node_id": error.node_id,
        "validation_issues": error.validation_issues,
    })
}

fn inspect() -> Result<Value, Value> {
    let mut raw = String::new();
    std::io::stdin()
        .read_to_string(&mut raw)
        .map_err(|error| refuse("invalid_request", format!("reading flow document: {error}")))?;
    let document = FlowDocument::from_json_str(&raw)
        .map_err(|error| refuse("invalid_graph", format!("the flow is not valid: {error}")))?;
    let inputs = document.normalized_inputs();
    let code_nodes: Vec<Value> = document
        .nodes
        .iter()
        .filter(|n| matches!(n.node_type.as_str(), "code" | "script"))
        .map(|n| {
            json!({
                "id": n.id,
                "label": n.label(),
                "code": n.data_str("code").or_else(|| n.data_str("script")).unwrap_or(""),
            })
        })
        .collect();
    Ok(json!({
        "ok": true,
        "id": document.id,
        "name": document.name,
        "format": document.format,
        "node_count": document.nodes.len(),
        "script_count": code_nodes.len(),
        "inputs": inputs,
        "code_nodes": code_nodes,
    }))
}

fn wrap_ts(default_name: &str) -> Result<Value, Value> {
    let mut source = String::new();
    std::io::stdin()
        .read_to_string(&mut source)
        .map_err(|error| refuse("invalid_request", format!("reading TypeScript source: {error}")))?;

    let mut name = default_name.to_owned();
    let mut description: Option<String> = None;
    for line in source.lines().take(12) {
        let trimmed = line.trim();
        if let Some(rest) = trimmed.strip_prefix("// @flow ") {
            if let Some(v) = rest.strip_prefix("name:").map(str::trim).filter(|v| !v.is_empty()) {
                name = v.to_owned();
            } else if let Some(v) = rest
                .strip_prefix("description:")
                .map(str::trim)
                .filter(|v| !v.is_empty())
            {
                description = Some(v.to_owned());
            }
        }
    }

    let contract = extract_script_contract(&source);
    let mut nodes: Vec<Value> = Vec::new();
    let mut edges: Vec<Value> = Vec::new();
    let mut iface_inputs: Vec<Value> = Vec::new();
    let mut iface_outputs: Vec<Value> = Vec::new();

    for (idx, (field_name, flow_type)) in contract.inputs.iter().enumerate() {
        let label = prettify_identifier(field_name);
        nodes.push(json!({
            "id": field_name,
            "type": "input",
            "position": { "x": 20, "y": 40 + (idx as i32) * 140 },
            "data": {
                "field": {
                    "name": field_name,
                    "label": label,
                    "type": flow_type,
                    "required": false,
                }
            }
        }));
        edges.push(json!({
            "id": format!("e-in-{field_name}"),
            "source": field_name,
            "sourceHandle": "output",
            "target": "code",
            "targetHandle": field_name,
        }));
        iface_inputs.push(json!({ "field": field_name }));
    }

    nodes.push(json!({
        "id": "code",
        "type": "code",
        "position": { "x": 380, "y": 80 },
        "data": {
            "label": name,
            "code": source,
            "contract": contract,
        }
    }));

    let output_names: Vec<String> = if contract.outputs.is_empty() {
        vec!["schematic".to_owned()]
    } else {
        contract.outputs.keys().cloned().collect()
    };
    for (idx, out_name) in output_names.iter().enumerate() {
        let out_id = format!("out-{out_name}");
        let data_type = if out_name == "schematic" || out_name == "build" {
            "schematic"
        } else {
            "any"
        };
        nodes.push(json!({
            "id": out_id,
            "type": "output",
            "position": { "x": 860, "y": 40 + (idx as i32) * 140 },
            "data": {
                "label": out_name,
                "dataType": data_type,
            }
        }));
        edges.push(json!({
            "id": format!("e-out-{out_name}"),
            "source": "code",
            "sourceHandle": out_name,
            "target": out_id,
            "targetHandle": "input",
        }));
        iface_outputs.push(json!({ "field": out_id }));
    }

    let mut metadata = Map::new();
    if let Some(desc) = description {
        metadata.insert("description".to_owned(), Value::String(desc));
    }

    let document = json!({
        "format": 3,
        "name": name,
        "version": "1.0.0",
        "metadata": metadata,
        "nodes": nodes,
        "edges": edges,
        "interface": {
            "version": 1,
            "inputs": iface_inputs,
            "outputs": iface_outputs,
        }
    });

    Ok(json!({
        "ok": true,
        "document": document,
    }))
}

fn prettify_identifier(name: &str) -> String {
    let mut out = String::with_capacity(name.len());
    for (idx, ch) in name.chars().enumerate() {
        if ch == '_' || ch == '-' {
            out.push(' ');
        } else if idx == 0 {
            out.extend(ch.to_uppercase());
        } else {
            out.push(ch);
        }
    }
    out
}

fn run() -> Result<Value, Value> {
    let directory = std::env::args()
        .nth(1)
        .ok_or_else(|| refuse("invalid_request", "usage: flow-runner <output directory>"))?;
    let directory = Path::new(&directory);

    let mut request = String::new();
    std::io::stdin()
        .read_to_string(&mut request)
        .map_err(|error| refuse("invalid_request", format!("reading the request: {error}")))?;
    let request: Request = serde_json::from_str(&request)
        .map_err(|error| refuse("invalid_request", format!("the request is not valid: {error}")))?;

    let document = FlowDocument::from_json_str(&request.document.to_string())
        .map_err(|error| refuse("invalid_graph", format!("the flow is not valid: {error}")))?;

    let mut options = EngineOptions {
        // Each run is a new process, so there is nothing to remember between runs.
        use_cache: false,
        trace: request.trace,
        ..EngineOptions::default()
    };
    if let Some(timeout) = request.timeout_ms {
        options.timeout_ms = timeout;
    }
    if let Some(megabytes) = request.max_memory_mb {
        let bytes = megabytes.saturating_mul(1024 * 1024);
        options.max_memory_bytes = bytes;
        options.max_total_host_bytes = bytes;
    }
    if let Some(blocks) = request.max_blocks {
        options.max_blocks_per_build = blocks.max(1);
    }
    if let Some(dv) = request.data_version {
        options.target_data_version = Some(dv);
    } else if let Some(ref mc_ver) = request.target_mc_version {
        options = options.with_target_mc_version(mc_ver).map_err(failed)?;
    }
    let target_dv = options.target_data_version;

    let worker_threads = limits::configure_rayon_threads(request.max_threads.unwrap_or(4));
    let os_enforcement = limits::apply_os_limits(options.timeout_ms, options.max_memory_bytes);

    let format = match request.schematic_format.as_deref() {
        None | Some("schem") => "schem",
        Some("litematic") => "litematic",
        Some("mcstructure") => "mcstructure",
        Some(other) => {
            return Err(refuse(
                "invalid_request",
                format!("unknown schematic_format: {other}"),
            ));
        }
    };

    let mut engine = FlowEngine::with_options(options).map_err(failed)?;
    let result = engine.run(&document, &request.inputs).map_err(failed)?;

    let mut outputs = Vec::new();
    for (index, (name, value)) in result.outputs.iter().enumerate() {
        // Names come from the flow; files are numbered so a name can never choose a path.
        let stem = format!("output-{index}");
        let artifact = match value {
            FlowValue::Schematic(_) => Some((
                "schematic",
                export_value_for_data_version(value, format, &stem, target_dv)
                    .map_err(|e| refuse("export_error", e))?,
            )),
            FlowValue::Image(_) => Some((
                "image",
                export_value_for_data_version(value, "png", &stem, None)
                    .map_err(|e| refuse("export_error", e))?,
            )),
            FlowValue::Artifact(artifact) => Some(("file", (**artifact).clone())),
            _ => None,
        };

        outputs.push(match artifact {
            Some((kind, artifact)) => {
                let extension = Path::new(&artifact.filename)
                    .extension()
                    .and_then(|extension| extension.to_str())
                    .filter(|extension| {
                        extension.len() <= 12 && extension.chars().all(|c| c.is_ascii_alphanumeric())
                    })
                    .unwrap_or("bin")
                    .to_ascii_lowercase();
                let file = format!("{stem}.{extension}");
                std::fs::write(directory.join(&file), &artifact.data)
                    .map_err(|error| refuse("export_error", format!("writing an output: {error}")))?;

                json!({
                    "name": name,
                    "kind": kind,
                    "file": file,
                    "format": artifact.format,
                    "bytes": artifact.data.len(),
                    "summary": value.to_json_summary(),
                })
            }
            None => json!({ "name": name, "kind": "value", "value": value.to_json_summary() }),
        });
    }

    Ok(json!({
        "ok": true,
        "outputs": outputs,
        "stats": result.stats,
        "logs": result.logs,
        "validation_issues": result.validation_issues,
        "trace": request.trace.then_some(&result.trace),
        "runtime": {
            "worker_threads": worker_threads,
            "peak_rust_heap_bytes": limits::peak_rust_heap_bytes(),
            "os_enforcement": os_enforcement,
        },
    }))
}
