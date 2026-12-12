//! OpenSchematic's panel-lib host: `panel_host` plus FlowNodes' modular editor views.
//!
//! Registers five native views backed by one shared [`HostWorkspace`] GPUI `Global`
//! wrapping the headless `flow_workspace::FlowWorkspace` from `FlowNodes`:
//! - `"flow.graph"` (`FlowGraphView`)
//! - `"flow.code"` (`FlowCodeEditorView`)
//! - `"flow.inputs"` (`FlowInputsView`)
//! - `"flow.problems"` (`FlowProblemsView`)
//! - `"flow.reference"` (`FlowReferenceView`)
mod host_bridge;

use std::cell::Cell;
use std::collections::HashSet;
use std::rc::Rc;
use std::sync::{Arc, Mutex, OnceLock};

use flow_editor_ui::flow_editor_core::host::HostCapabilities;
use flow_editor_ui::icon_provider::{IconProvider, set_default_icon_provider};
use flow_editor_ui::{
    CallbackEditorHost, FlowCodeEditorEvent, FlowCodeEditorOptions, FlowCodeEditorView,
    FlowGraphEvent, FlowGraphOptions, FlowGraphView, FlowInputsEvent, FlowInputsOptions,
    FlowInputsView, FlowProblemsEvent, FlowProblemsView, FlowReferenceEvent, FlowReferenceView,
};
use gpui::{App, AppContext as _, Entity, Focusable as _, RenderImage, Window};
use host_bridge::{HostWorkspace, shared_workspace};
use jni::{JavaVM, sys::jint};
use panel_host::native_view::{
    Emitter, NativeView, ViewCtx, image as native_image, image_generation as native_image_gen,
    register_view,
};
use serde_json::{Value, json};

struct IconRequestQueue {
    seen: HashSet<String>,
    pending: Vec<(String, &'static str)>,
}

fn icon_queue() -> &'static Mutex<IconRequestQueue> {
    static QUEUE: OnceLock<Mutex<IconRequestQueue>> = OnceLock::new();
    QUEUE.get_or_init(|| {
        Mutex::new(IconRequestQueue { seen: HashSet::new(), pending: Vec::new() })
    })
}

fn normalize_mc_id(raw: &str) -> String {
    let base = raw.trim().split('[').next().unwrap_or("").trim().to_ascii_lowercase();
    if base.is_empty() {
        base
    } else if base.contains(':') {
        base
    } else {
        format!("minecraft:{base}")
    }
}

/// Bridges `flow-editor-ui`'s `IconProvider` directly to `panel-lib-gpui`'s
/// `putNativeImage` binary pixel channel, requesting missing `32x32` Minecraft block/item icons
/// on demand from the connector without bundling any Mojang assets.
#[derive(Clone, Copy, Default)]
struct PanelLibIconProvider;

impl PanelLibIconProvider {
    fn lookup(&self, raw_id: &str, kind: &'static str) -> Option<Arc<RenderImage>> {
        let norm = normalize_mc_id(raw_id);
        if norm.is_empty() {
            return None;
        }
        let key = format!("{kind}:{norm}");
        if let Some(img) = native_image(&key) {
            return Some(img);
        }
        if let Ok(mut q) = icon_queue().lock() {
            if q.seen.insert(key) {
                q.pending.push((norm, kind));
            }
        }
        None
    }
}

impl IconProvider for PanelLibIconProvider {
    fn block_icon(&self, block_id: &str) -> Option<Arc<RenderImage>> {
        self.lookup(block_id, "block")
    }

    fn item_icon(&self, item_id: &str) -> Option<Arc<RenderImage>> {
        self.lookup(item_id, "item")
    }
}

fn flush_icon_requests(em: &Emitter) {
    let batch = match icon_queue().lock() {
        Ok(mut q) if !q.pending.is_empty() => std::mem::take(&mut q.pending),
        _ => return,
    };
    let icons: Vec<Value> =
        batch.into_iter().map(|(id, kind)| json!({ "id": id, "kind": kind })).collect();
    em.emit("request_icon", json!({ "icons": icons }));
}

fn sync_graph_thumbnails(
    props: &Value,
    ws: &Entity<HostWorkspace>,
    graph: &Entity<FlowGraphView>,
    last_sig: &Cell<(u64, u64)>,
    cx: &mut App,
) {
    let preview_key = props.get("previewKey").and_then(Value::as_str).unwrap_or("node:out");
    let preview_gen = props.get("previewGen").and_then(Value::as_u64).unwrap_or(0);
    let img_gen = native_image_gen(preview_key).unwrap_or(0);
    let sig = (preview_gen, img_gen);
    if sig == (0, 0) || sig == last_sig.get() {
        return;
    }
    let Some(img) = native_image(preview_key) else {
        return;
    };
    last_sig.set(sig);
    let summary = props.get("previewSummary").and_then(Value::as_str).unwrap_or("").to_string();
    let target_nodes: Vec<String> = ws
        .read(cx)
        .inner
        .document
        .nodes
        .iter()
        .filter(|n| n.node_type == "output" || n.node_type == "preview")
        .map(|n| n.id.clone())
        .collect();
    if target_nodes.is_empty() {
        return;
    }
    graph.update(cx, |v, cx| {
        for nid in target_nodes {
            v.set_node_thumbnail(nid, Some(Arc::clone(&img)), summary.clone(), cx);
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn JNI_OnLoad(vm: JavaVM, _reserved: *mut std::ffi::c_void) -> jint {
    // FlowNodes draws its toolbar icons from its own "studio/*.svg" catalog; panel_host serves gpui-component's.
    panel_host::assets::add_source(flow_editor_ui::icons::StudioAssets);
    set_default_icon_provider(Arc::new(PanelLibIconProvider));
    register_view("flow.code", flow_code);
    register_view("flow.graph", flow_graph);
    register_view("flow.inputs", flow_inputs);
    register_view("flow.problems", flow_problems);
    register_view("flow.reference", flow_reference);
    panel_host::jni_api::on_load(vm)
}

fn flag(props: &Value, key: &str) -> bool {
    props.get(key).and_then(Value::as_bool).unwrap_or(true)
}

fn flow_code(ctx: &ViewCtx, props: &Value, window: &mut Window, cx: &mut App) -> NativeView {
    let ws = shared_workspace(cx);
    ws.update(cx, |w, cx| {
        w.sync_from_props_cx(props, cx);
    });

    let caps = HostCapabilities {
        can_save: flag(props, "canSave"),
        can_run: flag(props, "canRun"),
        can_open_url: false,
        in_world_preview: false,
        async_save: false,
    };
    let options = FlowCodeEditorOptions {
        host: Arc::new(CallbackEditorHost::new(caps)),
        icons: Arc::new(PanelLibIconProvider),
        ..Default::default()
    };

    let (first_doc, first_ctx, first_run, init_gens) = {
        let w = ws.read(cx);
        (
            w.inner.active_script_document(),
            w.active_node_context(),
            w.inner.run_status.clone(),
            w.generations(),
        )
    };

    let editor = cx.new(|cx| FlowCodeEditorView::new(first_doc, options, window, cx));
    editor.update(cx, |e, cx| {
        e.set_node_context(first_ctx, cx);
        e.set_run_status(first_run, cx);
    });

    let last_reload = Rc::new(Cell::new(init_gens.code_reload_gen));
    let last_run_gen = Rc::new(Cell::new(init_gens.run_gen));
    let last_save_gen = Rc::new(Cell::new(init_gens.save_gen));
    let last_jump_seq = Rc::new(Cell::new(0u64));

    let em = ctx.emitter();
    let ws_ev = ws.clone();
    cx.subscribe(&editor, move |ed, ev: &FlowCodeEditorEvent, cx| match ev {
        FlowCodeEditorEvent::SourceChanged { .. } | FlowCodeEditorEvent::DiagnosticsChanged { .. } => {
            let src = ed.read(cx).source(cx);
            let summary = ws_ev.update(cx, |w, cx| {
                w.edit_code_cx(src, cx);
                w.summary_payload()
            });
            em.emit("doc_changed", summary);
        }
        FlowCodeEditorEvent::SaveRequested(d) => {
            let payload = ws_ev.update(cx, |w, cx| {
                w.edit_code_cx(d.source.clone(), cx);
                w.request_save_cx(cx)
            });
            em.emit("save", payload);
        }
        FlowCodeEditorEvent::RunRequested(d) => {
            let payload = ws_ev.update(cx, |w, cx| {
                w.edit_code_cx(d.source.clone(), cx);
                w.request_run_cx(cx)
            });
            em.emit("run", payload);
        }
    })
    .detach();

    let lr_obs = last_reload.clone();
    let lrg_obs = last_run_gen.clone();
    let lsg_obs = last_save_gen.clone();
    let lj_obs = last_jump_seq.clone();
    editor.update(cx, |_, cx| {
        cx.observe_in(&ws, window, move |e, ws, window, cx| {
            let (gens, jump) = {
                let w = ws.read(cx);
                (w.generations(), w.jump_target().cloned())
            };
            if gens.code_reload_gen != lr_obs.get() {
                lr_obs.set(gens.code_reload_gen);
                let (doc, nctx) = {
                    let w = ws.read(cx);
                    (w.inner.active_script_document(), w.active_node_context())
                };
                e.set_node_context(nctx, cx);
                e.set_document(doc, window, cx);
            }
            if gens.save_gen != lsg_obs.get() {
                lsg_obs.set(gens.save_gen);
                e.mark_saved(cx);
            }
            if gens.run_gen != lrg_obs.get() {
                lrg_obs.set(gens.run_gen);
                let status = ws.read(cx).inner.run_status.clone();
                e.set_run_status(status, cx);
            }
            if let Some(j) = jump
                && j.seq != lj_obs.get()
            {
                lj_obs.set(j.seq);
                e.jump_to_location(j.line_1, j.col_1, window, cx);
            }
        })
        .detach();
    });

    let focus = editor.read(cx).focus_handle(cx);
    let ws_props = ws.clone();
    let em_props = ctx.emitter();
    let ed_props = editor.clone();
    let lr_props = last_reload.clone();
    let lrg_props = last_run_gen.clone();
    let lsg_props = last_save_gen.clone();
    NativeView::new(editor).focus(focus).on_props(move |props, window, cx| {
        let mut should_save = false;
        let mut should_run = false;
        let summary_on_load = ws_props.update(cx, |w, cx| {
            let loaded = w.sync_from_props_cx(props, cx);
            should_save = w.take_save_seq(props);
            should_run = w.take_run_seq(props);
            if loaded { Some(w.summary_payload()) } else { None }
        });
        let gens = ws_props.read(cx).generations();
        if gens.code_reload_gen != lr_props.get() {
            lr_props.set(gens.code_reload_gen);
            let (doc, nctx) = {
                let w = ws_props.read(cx);
                (w.inner.active_script_document(), w.active_node_context())
            };
            ed_props.update(cx, |e, cx| {
                e.set_node_context(nctx, cx);
                e.set_document(doc, window, cx);
            });
        }
        if gens.save_gen != lsg_props.get() {
            lsg_props.set(gens.save_gen);
            ed_props.update(cx, |e, cx| e.mark_saved(cx));
        }
        if gens.run_gen != lrg_props.get() {
            lrg_props.set(gens.run_gen);
            let status = ws_props.read(cx).inner.run_status.clone();
            ed_props.update(cx, |e, cx| e.set_run_status(status, cx));
        }
        if let Some(sum) = summary_on_load {
            em_props.emit("doc_changed", sum);
        }
        flush_icon_requests(&em_props);
        if should_save {
            let payload = ws_props.update(cx, |w, cx| w.request_save_cx(cx));
            em_props.emit("save", payload);
        }
        if should_run {
            let payload = ws_props.update(cx, |w, cx| w.request_run_cx(cx));
            em_props.emit("run", payload);
        }
    })
}

fn flow_graph(ctx: &ViewCtx, props: &Value, window: &mut Window, cx: &mut App) -> NativeView {
    let ws = shared_workspace(cx);
    ws.update(cx, |w, cx| {
        w.sync_from_props_cx(props, cx);
    });

    let (init_doc, init_gens) = {
        let w = ws.read(cx);
        (w.inner.document.clone(), w.generations())
    };
    let options = FlowGraphOptions {
        icons: Arc::new(PanelLibIconProvider),
        show_run_button: flag(props, "canRun"),
        in_world_preview: false,
        ..Default::default()
    };
    let graph = cx.new(|cx| FlowGraphView::new(init_doc, options, window, cx));
    let init_dirty = ws.read(cx).is_dirty();
    graph.update(cx, |v, cx| v.set_dirty(init_dirty, cx));
    let last_thumb_sig = Rc::new(Cell::new((0u64, 0u64)));
    sync_graph_thumbnails(props, &ws, &graph, &last_thumb_sig, cx);

    let last_load = Rc::new(Cell::new(init_gens.load_gen));
    let last_graph = Rc::new(Cell::new(init_gens.graph_gen));

    let em = ctx.emitter();
    let ws_ev = ws.clone();
    let lg_ev = last_graph.clone();
    cx.subscribe(&graph, move |g, ev: &FlowGraphEvent, cx| match ev {
        FlowGraphEvent::DocumentChanged | FlowGraphEvent::InputValueChanged { .. } => {
            let doc = g.read(cx).document().clone();
            let summary = ws_ev.update(cx, |w, cx| {
                w.replace_graph_cx(doc, cx);
                lg_ev.set(w.generations().graph_gen);
                w.summary_payload()
            });
            em.emit("doc_changed", summary);
        }
        FlowGraphEvent::SelectionChanged(node_id) => {
            em.emit("selection", json!({ "nodeId": node_id }));
        }
        FlowGraphEvent::NodeActivated { node_id, node_type } => {
            if node_type == "code" {
                let label = ws_ev.update(cx, |w, cx| w.select_code_node_cx(node_id, cx));
                if let Some(title) = label {
                    em.emit("open_code", json!({ "nodeId": node_id, "nodeTitle": title }));
                }
            }
        }
        FlowGraphEvent::SaveRequested => {
            let payload = ws_ev.update(cx, |w, cx| w.request_save_cx(cx));
            em.emit("save", payload);
        }
        FlowGraphEvent::RunRequested => {
            let payload = ws_ev.update(cx, |w, cx| w.request_run_cx(cx));
            em.emit("run", payload);
        }
    })
    .detach();

    let g_obs = graph.clone();
    let ll_obs = last_load.clone();
    let lg_obs = last_graph.clone();
    cx.observe(&ws, move |ws, cx| {
        let (gens, dirty) = {
            let w = ws.read(cx);
            (w.generations(), w.is_dirty())
        };
        if gens.load_gen != ll_obs.get() || gens.graph_gen != lg_obs.get() {
            ll_obs.set(gens.load_gen);
            lg_obs.set(gens.graph_gen);
            let doc = ws.read(cx).inner.document.clone();
            g_obs.update(cx, |v, cx| v.set_document(doc, cx));
        }
        g_obs.update(cx, |v, cx| v.set_dirty(dirty, cx));
    })
    .detach();

    let focus = graph.read(cx).focus_handle(cx);
    let ws_props = ws.clone();
    let em_props = ctx.emitter();
    let g_props = graph.clone();
    let ll_props = last_load.clone();
    let lg_props = last_graph.clone();
    let lts_props = last_thumb_sig.clone();
    NativeView::new(graph).focus(focus).on_props(move |props, _window, cx| {
        let mut add_tpl = None;
        let mut should_save = false;
        let mut should_run = false;
        let summary_on_load = ws_props.update(cx, |w, cx| {
            let loaded = w.sync_from_props_cx(props, cx);
            add_tpl = w.take_add_node_template(props);
            should_save = w.take_save_seq(props);
            should_run = w.take_run_seq(props);
            if loaded { Some(w.summary_payload()) } else { None }
        });
        let (gens, dirty) = {
            let w = ws_props.read(cx);
            (w.generations(), w.is_dirty())
        };
        if gens.load_gen != ll_props.get() || gens.graph_gen != lg_props.get() {
            ll_props.set(gens.load_gen);
            lg_props.set(gens.graph_gen);
            let doc = ws_props.read(cx).inner.document.clone();
            g_props.update(cx, |v, cx| v.set_document(doc, cx));
        }
        g_props.update(cx, |v, cx| v.set_dirty(dirty, cx));
        if let Some(sum) = summary_on_load {
            em_props.emit("doc_changed", sum);
            lts_props.set((0, 0));
        }
        sync_graph_thumbnails(props, &ws_props, &g_props, &lts_props, cx);
        flush_icon_requests(&em_props);
        if let Some(tpl) = add_tpl {
            let (node, summary) = ws_props.update(cx, |w, cx| {
                let node = w.add_template_node_cx(tpl, cx);
                lg_props.set(w.generations().graph_gen);
                (node, w.summary_payload())
            });
            if let Some(node) = node {
                g_props.update(cx, |v, cx| v.add_node(node, cx));
                em_props.emit("doc_changed", summary);
            }
        }
        if should_save {
            let payload = ws_props.update(cx, |w, cx| w.request_save_cx(cx));
            em_props.emit("save", payload);
        }
        if should_run {
            let payload = ws_props.update(cx, |w, cx| w.request_run_cx(cx));
            em_props.emit("run", payload);
        }
    })
}

fn flow_inputs(ctx: &ViewCtx, props: &Value, window: &mut Window, cx: &mut App) -> NativeView {
    let ws = shared_workspace(cx);
    ws.update(cx, |w, cx| {
        w.sync_from_props_cx(props, cx);
    });

    let (init_doc, init_inputs) = {
        let w = ws.read(cx);
        (w.inner.document.clone(), w.generations().inputs_gen)
    };
    let options = FlowInputsOptions {
        icons: Arc::new(PanelLibIconProvider),
        show_run_button: flag(props, "showRunButton"),
        in_world_preview: false,
        show_title: false,
        ..Default::default()
    };
    let inputs = cx.new(|cx| FlowInputsView::new(init_doc, options, window, cx));
    let init_dirty = ws.read(cx).is_dirty();
    inputs.update(cx, |v, cx| v.set_dirty(init_dirty, cx));
    let last_inputs = Rc::new(Cell::new(init_inputs));

    let em = ctx.emitter();
    let ws_ev = ws.clone();
    let li_ev = last_inputs.clone();
    cx.subscribe(&inputs, move |_, ev: &FlowInputsEvent, cx| match ev {
        FlowInputsEvent::ValueChanged { node_id, value, .. } => {
            let summary = ws_ev.update(cx, |w, cx| {
                w.set_input_value_cx(node_id.clone(), value.clone(), cx);
                li_ev.set(w.generations().inputs_gen);
                w.summary_payload()
            });
            em.emit("doc_changed", summary);
        }
        FlowInputsEvent::PickFile { node_id, field_name, accept } => {
            em.emit(
                "pick_file",
                json!({ "nodeId": node_id, "fieldName": field_name, "accept": accept }),
            );
        }
        FlowInputsEvent::ClearFile { node_id, .. } => {
            let summary = ws_ev.update(cx, |w, cx| {
                w.set_input_file_cx(node_id.clone(), None, cx);
                li_ev.set(w.generations().inputs_gen);
                w.summary_payload()
            });
            em.emit("doc_changed", summary);
        }
        FlowInputsEvent::ResetDefaults => {
            let summary = ws_ev.update(cx, |w, cx| {
                w.reset_inputs_cx(cx);
                w.summary_payload()
            });
            em.emit("doc_changed", summary);
        }
        FlowInputsEvent::SaveRequested => {
            let payload = ws_ev.update(cx, |w, cx| w.request_save_cx(cx));
            em.emit("save", payload);
        }
        FlowInputsEvent::RunRequested => {
            let payload = ws_ev.update(cx, |w, cx| w.request_run_cx(cx));
            em.emit("run", payload);
        }
        FlowInputsEvent::EditField { .. } | FlowInputsEvent::EditSection { .. } => {}
    })
    .detach();

    let li_obs = last_inputs.clone();
    inputs.update(cx, |_, cx| {
        cx.observe_in(&ws, window, move |v, ws, window, cx| {
            let (inputs_gen, dirty) = {
                let w = ws.read(cx);
                (w.generations().inputs_gen, w.is_dirty())
            };
            if inputs_gen != li_obs.get() {
                li_obs.set(inputs_gen);
                let doc = ws.read(cx).inner.document.clone();
                v.set_document(doc, window, cx);
            }
            v.set_dirty(dirty, cx);
        })
        .detach();
    });

    let focus = inputs.read(cx).focus_handle(cx);
    let ws_props = ws.clone();
    let em_props = ctx.emitter();
    let in_props = inputs.clone();
    let li_props = last_inputs.clone();
    NativeView::new(inputs).focus(focus).on_props(move |props, window, cx| {
        let summary_on_load = ws_props.update(cx, |w, cx| {
            if w.sync_from_props_cx(props, cx) {
                Some(w.summary_payload())
            } else {
                None
            }
        });
        let (inputs_gen, dirty) = {
            let w = ws_props.read(cx);
            (w.generations().inputs_gen, w.is_dirty())
        };
        in_props.update(cx, |v, cx| {
            if inputs_gen != li_props.get() {
                li_props.set(inputs_gen);
                let doc = ws_props.read(cx).inner.document.clone();
                v.set_document(doc, window, cx);
            }
            v.set_dirty(dirty, cx);
        });
        if let Some(sum) = summary_on_load {
            em_props.emit("doc_changed", sum);
        }
        flush_icon_requests(&em_props);
    })
}

fn flow_problems(ctx: &ViewCtx, props: &Value, _window: &mut Window, cx: &mut App) -> NativeView {
    let ws = shared_workspace(cx);
    ws.update(cx, |w, cx| {
        w.sync_from_props_cx(props, cx);
    });

    let (init_items, init_prob_gen) = {
        let w = ws.read(cx);
        (w.problem_items(), w.generations().problems_gen)
    };
    let problems = cx.new(FlowProblemsView::new);
    problems.update(cx, |v, cx| v.set_problems(init_items, cx));
    let last_prob_gen = Rc::new(Cell::new(init_prob_gen));

    let em = ctx.emitter();
    let ws_ev = ws.clone();
    cx.subscribe(&problems, move |_, ev: &FlowProblemsEvent, cx| match ev {
        FlowProblemsEvent::JumpTo { doc_id, line_1, col_1 } => {
            ws_ev.update(cx, |w, cx| {
                w.request_jump_cx(doc_id, *line_1, *col_1, cx);
            });
            em.emit(
                "jump_to",
                json!({ "nodeId": doc_id, "line": line_1, "col": col_1 }),
            );
        }
    })
    .detach();

    let p_obs = problems.clone();
    let lp_obs = last_prob_gen.clone();
    cx.observe(&ws, move |ws, cx| {
        let prob_gen = ws.read(cx).generations().problems_gen;
        if prob_gen != lp_obs.get() {
            lp_obs.set(prob_gen);
            let items = ws.read(cx).problem_items();
            p_obs.update(cx, |v, cx| v.set_problems(items, cx));
        }
    })
    .detach();

    let focus = problems.read(cx).focus_handle(cx);
    let ws_props = ws.clone();
    let p_props = problems.clone();
    let lp_props = last_prob_gen.clone();
    NativeView::new(problems).focus(focus).on_props(move |props, _window, cx| {
        ws_props.update(cx, |w, cx| {
            w.sync_from_props_cx(props, cx);
        });
        let prob_gen = ws_props.read(cx).generations().problems_gen;
        if prob_gen != lp_props.get() {
            lp_props.set(prob_gen);
            let items = ws_props.read(cx).problem_items();
            p_props.update(cx, |v, cx| v.set_problems(items, cx));
        }
    })
}

fn flow_reference(ctx: &ViewCtx, _props: &Value, window: &mut Window, cx: &mut App) -> NativeView {
    let reference = cx.new(|cx| FlowReferenceView::new_default(window, cx));
    let em = ctx.emitter();
    cx.subscribe(&reference, move |_, ev: &FlowReferenceEvent, _| match ev {
        FlowReferenceEvent::InsertCode(code) => em.emit("insert_code", json!({ "code": code })),
        FlowReferenceEvent::CopyCode(code) => em.emit("copy_code", json!({ "code": code })),
        FlowReferenceEvent::CloseRequested => em.emit("close", json!({})),
    })
    .detach();
    let focus = reference.read(cx).focus_handle(cx);
    NativeView::new(reference).focus(focus)
}
