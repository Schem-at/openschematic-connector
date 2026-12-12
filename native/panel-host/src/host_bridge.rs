//! Thin GPUI + Kotlin FFI host bridge wrapping the shared headless [`FlowWorkspace`]
//! from `flow-workspace` (re-exported via `flow_editor_ui::flow_workspace`).
//!
//! All editing semantics (document loading, `.flow.ts` `input.<kind>(...)` sync,
//! surviving-value preservation, dirty state, undo/redo, diagnostics, save payloads)
//! live in `flow_workspace::FlowWorkspace`. This file implements only the thin
//! Minecraft/Kotlin FFI host traits (`WorkspaceStore`, `WorkspaceRunner`, `WorkspacePreview`),
//! the local `EditorNodeContext` helper, and GPUI `Global` wiring.

use std::collections::{BTreeMap, VecDeque};

use flow_editor_ui::code_editor::{EditorNodeContext, PortHint};
use flow_editor_ui::flow_editor_core::flow_doc::{
    FlowDocument, FlowNode, FlowPosition, NodeTemplate, extract_node_ports,
};
use flow_editor_ui::flow_editor_core::run_types::RunStatus;
use flow_editor_ui::flow_workspace::{
    DocumentFormat, FilePickKind, FlowWorkspace, JumpTarget, PickedFile, PreviewUpdate,
    RunRequest, RunSubmission, SaveAck, SavePayload, StoredDocument, WorkspaceCommand,
    WorkspaceEvent, WorkspaceGenerations, WorkspacePreview, WorkspaceRunner, WorkspaceStore,
};
use flow_editor_ui::ProblemItem;
use gpui::{App, AppContext as _, Context, Entity, Global};
use serde_json::{Map, Value, json};

/// Kotlin FFI implementation of [`WorkspaceStore`]: queues async save payloads for the
/// panel-lib event channel (`SaveAck::Pending`) until Kotlin confirms disk persistence.
#[derive(Default)]
pub struct KotlinFfiStore {
    pub pending_saves: VecDeque<SavePayload>,
    pub last_saved_payload: Option<SavePayload>,
}

impl WorkspaceStore for KotlinFfiStore {
    fn load(&mut self, doc_id: &str) -> Result<StoredDocument, String> {
        Err(format!(
            "KotlinFfiStore receives documents via panel-lib props (requested '{doc_id}')"
        ))
    }

    fn save(&mut self, payload: &SavePayload) -> Result<SaveAck, String> {
        self.last_saved_payload = Some(payload.clone());
        self.pending_saves.push_back(payload.clone());
        Ok(SaveAck::Pending)
    }

    fn pick_file(&mut self, _kind: FilePickKind) -> Result<Option<PickedFile>, String> {
        Ok(None)
    }
}

/// Kotlin FFI implementation of [`WorkspaceRunner`]: queues async run requests for the
/// panel-lib event channel (`RunSubmission::Pending`) executed by local `flow-runner`.
#[derive(Default)]
pub struct KotlinFfiRunner {
    next_run_id: u64,
    pub pending_runs: VecDeque<RunRequest>,
    pub last_run_request: Option<RunRequest>,
    pub cancelled_runs: Vec<u64>,
}

impl WorkspaceRunner for KotlinFfiRunner {
    fn start_run(&mut self, req: &RunRequest) -> Result<RunSubmission, String> {
        self.next_run_id += 1;
        self.last_run_request = Some(req.clone());
        self.pending_runs.push_back(req.clone());
        Ok(RunSubmission::Pending { run_id: self.next_run_id })
    }

    fn cancel_run(&mut self, run_id: u64) {
        self.cancelled_runs.push(run_id);
    }
}

/// Kotlin FFI implementation of [`WorkspacePreview`]: records preview staleness updates
/// alongside the connector's Minecraft offscreen preview renderer.
#[derive(Default)]
pub struct KotlinFfiPreview {
    pub latest: Option<PreviewUpdate>,
}

impl WorkspacePreview for KotlinFfiPreview {
    fn notify_preview(&mut self, update: PreviewUpdate) {
        self.latest = Some(update);
    }
}

/// Shared host workspace entity backing all five in-game FlowNodes native views.
pub struct HostWorkspace {
    pub inner: FlowWorkspace,
    pub store: KotlinFfiStore,
    pub runner: KotlinFfiRunner,
    pub preview: KotlinFfiPreview,
    last_add_node_seq: i64,
    last_save_seq: i64,
    last_run_seq: i64,
    last_save_ack_seq: i64,
}

#[derive(Clone)]
struct SharedWorkspaceGlobal(Entity<HostWorkspace>);

impl Global for SharedWorkspaceGlobal {}

pub fn shared_workspace(cx: &mut App) -> Entity<HostWorkspace> {
    if let Some(g) = cx.try_global::<SharedWorkspaceGlobal>() {
        return g.0.clone();
    }
    let entity = cx.new(|_| HostWorkspace::new());
    cx.set_global(SharedWorkspaceGlobal(entity.clone()));
    entity
}

impl HostWorkspace {
    pub fn new() -> Self {
        Self {
            inner: FlowWorkspace::empty(),
            store: KotlinFfiStore::default(),
            runner: KotlinFfiRunner::default(),
            preview: KotlinFfiPreview::default(),
            last_add_node_seq: 0,
            last_save_seq: 0,
            last_run_seq: 0,
            last_save_ack_seq: 0,
        }
    }

    pub fn generations(&self) -> WorkspaceGenerations {
        self.inner.generations()
    }

    pub fn is_dirty(&self) -> bool {
        self.inner.is_dirty()
    }

    pub fn is_flow_json(&self) -> bool {
        self.inner.format == DocumentFormat::FlowJson
    }

    pub fn jump_target(&self) -> Option<&JumpTarget> {
        self.inner.jump_target()
    }

    pub fn problem_items(&self) -> Vec<ProblemItem> {
        self.inner.all_problems().into_iter().map(ProblemItem::from).collect()
    }

    pub fn active_node_context(&self) -> EditorNodeContext {
        let Some(id) = self.inner.active_code_node_id.as_deref() else {
            return EditorNodeContext::default();
        };
        match self.inner.document.find_node(id) {
            Some(node) => node_context_for(node),
            None => EditorNodeContext::default(),
        }
    }

    /// Synchronize document load, save acknowledgment, active code node, and run status
    /// from panel-lib props. Returns `true` if a new document/revision was loaded.
    pub fn sync_from_props(&mut self, props: &Value) -> bool {
        let mut loaded = false;
        let doc_val = props.get("doc");
        let file_id = doc_val
            .and_then(|d| d.get("id"))
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        let revision = props.get("revision").and_then(Value::as_i64).unwrap_or(0);

        if !file_id.is_empty()
            && (file_id != self.inner.file_id || revision != self.inner.revision)
        {
            let title = doc_val
                .and_then(|d| d.get("title"))
                .and_then(Value::as_str)
                .unwrap_or("Script")
                .to_string();
            let format = match doc_val.and_then(|d| d.get("format")).and_then(Value::as_str) {
                Some("json") => DocumentFormat::FlowJson,
                Some("ts") => DocumentFormat::TypeScript,
                _ if file_id.ends_with(".flow.json") => DocumentFormat::FlowJson,
                _ => DocumentFormat::TypeScript,
            };
            let content = doc_val
                .and_then(|d| d.get("content").or_else(|| d.get("source")))
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_string();
            let active_code_node_id = doc_val
                .and_then(|d| d.get("activeNodeId"))
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
                .map(str::to_string);

            self.dispatch(WorkspaceCommand::LoadDocument {
                id: file_id,
                title,
                format,
                revision,
                content,
                active_code_node_id,
            });
            loaded = true;
        } else if let Some(req_node) = doc_val
            .and_then(|d| d.get("activeNodeId"))
            .and_then(Value::as_str)
            && !req_node.is_empty()
            && self.inner.active_code_node_id.as_deref() != Some(req_node)
        {
            self.dispatch(WorkspaceCommand::SelectCodeNode(req_node.to_string()));
        }

        if let Some(ack) = props.get("saveAck")
            && let Some(seq) = ack.get("seq").and_then(Value::as_i64)
            && seq > self.last_save_ack_seq
        {
            self.last_save_ack_seq = seq;
            if let Some(err) = ack.get("error").and_then(Value::as_str).filter(|s| !s.is_empty()) {
                self.dispatch(WorkspaceCommand::MarkSaveFailed(err.to_string()));
            } else {
                let saved_content = self
                    .store
                    .last_saved_payload
                    .as_ref()
                    .map(|p| p.content.clone())
                    .unwrap_or_else(|| self.inner.serialize_content());
                self.dispatch(WorkspaceCommand::MarkSaved {
                    content: saved_content,
                    revision: None,
                });
            }
        }

        if let Some(run_val) = props.get("run")
            && let Some((status, error_node_id)) = parse_run_status(run_val)
            && (status != self.inner.run_status || error_node_id != self.inner.run_error_node_id)
        {
            self.dispatch(WorkspaceCommand::ApplyRunStatus { status, error_node_id });
        }

        loaded
    }

    pub fn sync_from_props_cx(&mut self, props: &Value, cx: &mut Context<Self>) -> bool {
        let before = self.inner.generations();
        let loaded = self.sync_from_props(props);
        if loaded || self.inner.generations() != before {
            cx.notify();
        }
        loaded
    }

    pub fn take_add_node_template(&mut self, props: &Value) -> Option<NodeTemplate> {
        let obj = props.get("addNode")?;
        let seq = obj.get("seq").and_then(Value::as_i64)?;
        if seq <= self.last_add_node_seq {
            return None;
        }
        self.last_add_node_seq = seq;
        let key = obj.get("template").and_then(Value::as_str)?;
        parse_node_template(key)
    }

    pub fn take_save_seq(&mut self, props: &Value) -> bool {
        let Some(seq) = props.get("saveSeq").and_then(Value::as_i64) else {
            return false;
        };
        if seq <= self.last_save_seq {
            return false;
        }
        self.last_save_seq = seq;
        true
    }

    pub fn take_run_seq(&mut self, props: &Value) -> bool {
        let Some(seq) = props.get("runSeq").and_then(Value::as_i64) else {
            return false;
        };
        if seq <= self.last_run_seq {
            return false;
        }
        self.last_run_seq = seq;
        true
    }

    pub fn edit_code(&mut self, source: String) {
        self.dispatch(WorkspaceCommand::EditCode {
            node_id: None,
            source,
            sync_now: true,
        });
    }

    pub fn edit_code_cx(&mut self, source: String, cx: &mut Context<Self>) {
        let before = self.inner.generations();
        self.edit_code(source);
        if self.inner.generations() != before {
            cx.notify();
        }
    }

    pub fn replace_graph_cx(&mut self, doc: FlowDocument, cx: &mut Context<Self>) {
        self.dispatch(WorkspaceCommand::ReplaceGraphDocument(doc));
        cx.notify();
    }

    pub fn set_input_value_cx(&mut self, node_id: String, value: Value, cx: &mut Context<Self>) {
        self.dispatch(WorkspaceCommand::SetInputValue { node_id, value });
        cx.notify();
    }

    pub fn set_input_file_cx(
        &mut self,
        node_id: String,
        file_path: Option<String>,
        cx: &mut Context<Self>,
    ) {
        self.dispatch(WorkspaceCommand::SetInputFile { node_id, file_path });
        cx.notify();
    }

    pub fn reset_inputs_cx(&mut self, cx: &mut Context<Self>) {
        self.dispatch(WorkspaceCommand::ResetInputs);
        cx.notify();
    }

    pub fn select_code_node_cx(&mut self, node_id: &str, cx: &mut Context<Self>) -> Option<String> {
        let node = self.inner.document.find_node(node_id)?;
        if node.node_type != "code" {
            return None;
        }
        let label = node.label().to_string();
        self.dispatch(WorkspaceCommand::SelectCodeNode(node_id.to_string()));
        cx.notify();
        Some(label)
    }

    pub fn request_jump_cx(
        &mut self,
        node_id: &str,
        line_1: usize,
        col_1: usize,
        cx: &mut Context<Self>,
    ) {
        self.dispatch(WorkspaceCommand::JumpToProblem {
            node_id: Some(node_id.to_string()),
            line_1,
            col_1,
        });
        cx.notify();
    }

    pub fn add_template_node_cx(
        &mut self,
        template: NodeTemplate,
        cx: &mut Context<Self>,
    ) -> Option<FlowNode> {
        let prev_len = self.inner.document.nodes.len();
        let (x, y) = next_node_position(&self.inner.document);
        self.dispatch(WorkspaceCommand::AddTemplateNode {
            template,
            position: FlowPosition { x, y },
        });
        cx.notify();
        if self.inner.document.nodes.len() > prev_len {
            self.inner.document.nodes.last().cloned()
        } else {
            None
        }
    }

    /// Triggers a workspace save through [`KotlinFfiStore`] (`SaveAck::Pending`) and returns
    /// the JSON payload to emit to Kotlin's `"save"` handler.
    pub fn request_save(&mut self) -> Value {
        let events = self.dispatch(WorkspaceCommand::RequestSave);
        let payload = events
            .into_iter()
            .find_map(|ev| match ev {
                WorkspaceEvent::SaveRequested(p) => Some(p),
                _ => None,
            })
            .unwrap_or_else(|| self.inner.build_save_payload());
        let _ = self.store.save(&payload);
        json!({
            "id": payload.doc_id,
            "isFlowJson": payload.format == DocumentFormat::FlowJson,
            "content": payload.content,
            "source": payload.content,
            "flowJson": payload.flow_json,
        })
    }

    pub fn request_save_cx(&mut self, cx: &mut Context<Self>) -> Value {
        let v = self.request_save();
        cx.notify();
        v
    }

    /// Triggers a workspace run through [`KotlinFfiRunner`] (`RunSubmission::Pending`) and returns
    /// the JSON payload to emit to Kotlin's `"run"` handler (including live input overrides mapped
    /// by field name for standalone `.flow.ts` scripts).
    pub fn request_run(&mut self) -> Value {
        if self.inner.has_pending_script_sync() {
            self.dispatch(WorkspaceCommand::FlushScriptSync);
        }
        let req = self.inner.build_run_request();
        let _ = self.runner.start_run(&req);
        let content = self.inner.serialize_content();
        let input_values = self.input_values_by_name();
        json!({
            "id": self.inner.file_id,
            "isFlowJson": self.is_flow_json(),
            "content": content,
            "source": content,
            "inputValues": input_values,
        })
    }

    pub fn request_run_cx(&mut self, cx: &mut Context<Self>) -> Value {
        let v = self.request_run();
        cx.notify();
        v
    }

    pub fn input_values_by_name(&self) -> Map<String, Value> {
        let mut by_name = Map::new();
        for inp in self.inner.input_summaries() {
            let v = match inp.file {
                Some(path) => Value::String(path),
                None => inp.value,
            };
            by_name.insert(inp.name, v);
        }
        by_name
    }

    pub fn summary_payload(&self) -> Value {
        let active_title = self
            .inner
            .active_code_node_id
            .as_deref()
            .and_then(|id| self.inner.document.find_node(id))
            .map(|n| n.label().to_string())
            .unwrap_or_default();
        json!({
            "id": self.inner.file_id,
            "isFlowJson": self.is_flow_json(),
            "dirty": self.inner.is_dirty(),
            "nodeCount": self.inner.document.nodes.len(),
            "edgeCount": self.inner.document.edges.len(),
            "inputCount": self.inner.input_summaries().len(),
            "problemCount": self.inner.all_problems().len(),
            "activeNodeId": self.inner.active_code_node_id,
            "activeNodeTitle": active_title,
        })
    }

    fn dispatch(&mut self, cmd: WorkspaceCommand) -> Vec<WorkspaceEvent> {
        let events = self.inner.dispatch(cmd);
        for ev in &events {
            if let WorkspaceEvent::PreviewUpdated(update) = ev {
                self.preview.notify_preview(update.clone());
            }
        }
        events
    }
}

fn node_context_for(node: &FlowNode) -> EditorNodeContext {
    let ports = extract_node_ports(node);
    EditorNodeContext {
        node_id: node.id.clone(),
        node_title: node.label(),
        inputs: ports
            .inputs
            .into_iter()
            .map(|p| PortHint {
                id: p.id.clone(),
                label: p.label,
                type_name: p.flow_type.display_name(),
            })
            .collect(),
        outputs: ports
            .outputs
            .into_iter()
            .map(|p| PortHint {
                id: p.id.clone(),
                label: p.label,
                type_name: p.flow_type.display_name(),
            })
            .collect(),
    }
}

fn next_node_position(doc: &FlowDocument) -> (f64, f64) {
    if doc.nodes.is_empty() {
        return (120.0, 120.0);
    }
    let max_x = doc.nodes.iter().map(|n| n.position.x).fold(0.0_f64, f64::max);
    let avg_y = doc.nodes.iter().map(|n| n.position.y).sum::<f64>() / doc.nodes.len() as f64;
    (max_x + 260.0, avg_y)
}

fn parse_run_status(r: &Value) -> Option<(RunStatus, Option<String>)> {
    let state = r.get("state").and_then(Value::as_str)?;
    let message = r.get("message").and_then(Value::as_str).unwrap_or("").to_string();
    let node_id = r.get("nodeId").and_then(Value::as_str).map(str::to_string);
    let status = match state {
        "running" => RunStatus::Running,
        "ok" => RunStatus::Succeeded { summary: message },
        "error" => {
            let line = r.get("line").and_then(Value::as_u64);
            let col = r.get("col").and_then(Value::as_u64).unwrap_or(1);
            RunStatus::Failed {
                message,
                location: line.map(|l| (l as usize, col as usize)),
            }
        }
        _ => RunStatus::Idle,
    };
    Some((status, node_id))
}

pub fn parse_node_template(key: &str) -> Option<NodeTemplate> {
    Some(match key {
        "code" => NodeTemplate::Code,
        "input.number" => NodeTemplate::InputNumber,
        "input.string" => NodeTemplate::InputString,
        "input.boolean" => NodeTemplate::InputBoolean,
        "input.enum" => NodeTemplate::InputEnum,
        "input.block" => NodeTemplate::InputBlock,
        "input.palette" => NodeTemplate::InputPalette,
        "input.vec3" => NodeTemplate::InputVec3,
        "shape.box" => NodeTemplate::ShapeBox,
        "shape.sphere" => NodeTemplate::ShapeSphere,
        "shape.cylinder" => NodeTemplate::ShapeCylinder,
        "build.paste" => NodeTemplate::BuildPaste,
        "build.transform" => NodeTemplate::BuildTransform,
        "output" => NodeTemplate::Output,
        "preview" => NodeTemplate::Preview,
        "export" => NodeTemplate::Export,
        _ => return None,
    })
}

/// Helper used by tests and Kotlin FFI adapters to inspect input values keyed by field name.
#[allow(dead_code)]
pub fn map_input_values_by_name(ws: &FlowWorkspace) -> BTreeMap<String, Value> {
    ws.input_summaries()
        .into_iter()
        .map(|inp| {
            let v = inp.file.map(Value::String).unwrap_or(inp.value);
            (inp.name, v)
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn host_bridge_wires_shared_flow_workspace_for_ts_live_inputs_and_save() {
        let mut host = HostWorkspace::new();
        let initial_ts = r#"// @flow name: Input Sync Check
const height = input.slider('height', { min: 2, max: 16, step: 1, default: 8 });
const wall = input.block('wall', 'minecraft:stone_bricks');

const b = Build.create('Check');
b.box(0, 0, 0, 0, height, 0, wall);
return { schematic: b };
"#;
        let load_props = json!({
            "doc": {
                "id": "input-sync-check.flow.ts",
                "title": "Input Sync Check",
                "format": "ts",
                "content": initial_ts,
            },
            "revision": 1,
        });
        assert!(host.sync_from_props(&load_props));
        assert!(!host.is_dirty());

        // 1. Initial load auto-syncs input.<kind>() calls into field nodes.
        let init_inputs = host.inner.input_summaries();
        assert_eq!(init_inputs.len(), 2, "expected height + wall synced on load");
        assert_eq!(host.summary_payload()["inputCount"], json!(2));

        // Tweak height = 14 so we verify surviving values are preserved across code edits.
        let height_node_id = init_inputs
            .iter()
            .find(|i| i.name == "height")
            .unwrap()
            .node_id
            .clone();
        host.dispatch(WorkspaceCommand::SetInputValue {
            node_id: height_node_id,
            value: json!(14),
        });
        assert_eq!(host.input_values_by_name().get("height"), Some(&json!(14)));

        // 2. Add `const value = input.schematic("value");` while typing.
        let edited_add = format!(
            "{}\n",
            initial_ts.replace(
                "const b = Build.create('Check');",
                "const value = input.schematic(\"value\");\nconst b = Build.create('Check');"
            )
        );
        host.edit_code(edited_add.clone());
        assert!(host.is_dirty(), "editing .flow.ts code must mark dirty");
        let after_add = host.inner.input_summaries();
        assert_eq!(after_add.len(), 3, "expected height + wall + value live while typing");
        assert!(after_add.iter().any(|i| i.name == "value" && i.node_type == "file_input"));
        assert_eq!(
            host.input_values_by_name().get("height"),
            Some(&json!(14)),
            "surviving height value must be preserved"
        );

        // 3. Rename `wall` -> `facade`, change `value` kind to `boolean`, remove `height`.
        let edited_all = r#"// @flow name: Input Sync Check
const facade = input.block('facade', 'minecraft:stone_bricks');
const value = input.boolean('value', true);

const b = Build.create('Check');
return { schematic: b };
"#;
        host.edit_code(edited_all.to_string());
        let after_all = host.inner.input_summaries();
        assert_eq!(after_all.len(), 2);
        assert!(after_all.iter().any(|i| i.name == "facade"));
        assert!(after_all.iter().any(|i| i.name == "value" && i.node_type != "file_input"));
        assert!(!after_all.iter().any(|i| i.name == "height"));

        // 4. Request save via KotlinFfiStore (SaveAck::Pending) -> confirm via saveAck prop.
        let save_event = host.request_save();
        assert_eq!(save_event["id"], json!("input-sync-check.flow.ts"));
        assert_eq!(save_event["isFlowJson"], json!(false));
        assert_eq!(save_event["content"], json!(edited_all));
        assert!(host.store.last_saved_payload.is_some());
        assert!(host.inner.is_save_in_flight());

        let ack_props = json!({
            "doc": { "id": "input-sync-check.flow.ts", "format": "ts", "content": edited_all },
            "revision": 1,
            "saveAck": { "seq": 1 },
        });
        host.sync_from_props(&ack_props);
        assert!(!host.is_dirty(), "saveAck clears dirty state");
        assert!(!host.inner.is_save_in_flight());

        // 5. Request run via KotlinFfiRunner -> verifies inputValues mapped by field name.
        let run_event = host.request_run();
        assert!(host.runner.last_run_request.is_some());
        assert_eq!(run_event["inputValues"]["value"], json!(true));
        assert_eq!(run_event["inputValues"]["facade"], json!("minecraft:stone_bricks"));
    }
}
