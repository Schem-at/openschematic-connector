//! Single-source TypeScript declaration (`.d.ts`) and Markdown reference generators
//! emitted directly from `flow-api-spec` (zero hand-written duplication).

use std::collections::BTreeMap;
use std::fmt::Write;

use flow_api_spec::{
    API_SPECS, ApiCategory, ApiEntryKind, ApiSpec, EXPRESSION_LANGUAGE_DOC, GuideBlock, OptionSpec,
    ParamSpec, RUN_LIMITS, SCRIPT_GUIDES,
};

/// Emit ambient TypeScript declarations (`openschematic-flow.d.ts`) from `flow_api_spec::API_SPECS`.
pub fn emit_dts() -> String {
    let mut out = String::with_capacity(48 * 1024);
    out.push_str(
        "// Auto-generated from FlowNodes `flow-api-spec` — do not edit by hand.\n\
         // Regenerated automatically by OpenSchematic Connector.\n\n",
    );

    // Helper structural types referenced in signatures/options.
    out.push_str(
        "declare type Vec3 = [number, number, number] | { x: number; y: number; z: number };\n\
         declare type BlockPos = [number, number, number];\n\
         declare type Bounds3D = [number, number, number, number, number, number];\n\
         declare type FileInput = Uint8Array | string | { name?: string; data?: Uint8Array | string; base64?: string };\n\
         declare type FileOutput = { format: string; filename?: string; data?: Uint8Array; base64?: string };\n\
         declare type PaletteSpec = { preset?: string; include?: string[]; exclude?: string[]; replace?: Record<string, string> };\n\
         declare type PaletteResult = { palette: Palette; ids: string[]; replace: Record<string, string> };\n\
         declare type ContainerItemSpec = string | [string, number] | { id: string; count?: number; slot?: number; name?: string; components?: Record<string, any> };\n\
         declare type ItemSpec = ContainerItemSpec;\n\
         declare type ContainerItems = number | ContainerItemSpec[] | Record<string, number | ContainerItemSpec>;\n\
         declare type BiomeRule = { name?: string; minHeight?: number; maxHeight?: number; minMoisture?: number; maxMoisture?: number; surface?: string; subsurface?: string; [key: string]: any };\n\
         declare type ContainerOptions = { facing?: string; name?: string; signal?: number; signalItem?: string; [key: string]: any };\n\
         declare type ChestOptions = ContainerOptions & { type?: 'single' | 'left' | 'right' };\n\
         declare type PixelArtOptions = { orientation?: 'wall_xy' | 'floor_xz' | 'wall_zy' | string; dither?: 'floyd_steinberg' | 'bayer4' | 'none' | string; alphaThreshold?: number; [key: string]: any };\n\
         declare type GridFromFieldOptions = { xMin?: number; xMax?: number; zMin?: number; zMax?: number; y?: number; [key: string]: any };\n\
         declare type OklabGradientOptions = { axis?: 'x' | 'y' | 'z' | string; min?: number; max?: number; palette?: string; [key: string]: any };\n\
         declare type VoxelizeOptions = { name?: string; bounds?: Bounds3D; [key: string]: any };\n\n",
    );

    let mut by_receiver: BTreeMap<&'static str, Vec<&'static ApiSpec>> = BTreeMap::new();
    for spec in API_SPECS {
        by_receiver.entry(spec.receiver).or_default().push(spec);
    }

    // 1. Classes (`Build`, `Field`, `Material`, `Grid`, `Image`, `Palette`, `Sim`, `BuildAnimation`, `McfunctionBuilder`)
    let class_names = [
        "Build",
        "Field",
        "Material",
        "Grid",
        "Image",
        "Palette",
        "Sim",
        "BuildAnimation",
        "McfunctionBuilder",
    ];
    for cls in class_names {
        if let Some(top) = API_SPECS
            .iter()
            .find(|s| s.receiver == "global" && s.name == cls)
        {
            write_jsdoc(&mut out, "", top);
        }
        let _ = writeln!(out, "declare class {cls} {{");
        if let Some(statics) = by_receiver.get(cls) {
            for spec in statics {
                emit_member(&mut out, "  ", spec, true, true);
            }
        }
        let inst_key = format!("{cls}#");
        if let Some(methods) = by_receiver.get(inst_key.as_str()) {
            for spec in methods {
                emit_member(&mut out, "  ", spec, false, true);
            }
        }
        out.push_str("}\n\n");
    }

    // 2. Module namespaces (`Blocks`, `Bytes`, `Random`, `Calculator`, `Easing`, `Table`, `Progress`, `Logger`, `Mcfunction`, `Schemati`, `world`)
    let module_names = [
        "Blocks",
        "Bytes",
        "Random",
        "Calculator",
        "Easing",
        "Table",
        "Progress",
        "Logger",
        "Mcfunction",
        "Schemati",
        "world",
    ];
    for module in module_names {
        if let Some(top) = API_SPECS
            .iter()
            .find(|s| s.receiver == "global" && s.name == module)
        {
            write_jsdoc(&mut out, "", top);
        }
        let _ = writeln!(out, "declare const {module}: {{");
        if let Some(members) = by_receiver.get(module) {
            for spec in members {
                emit_member(&mut out, "  ", spec, false, false);
            }
        }
        out.push_str("};\n\n");
    }

    // 3. `input` helper API & `inputs` bag
    out.push_str(
        "/** Declare typed parameters in single-file scripts (`.flow.ts` or simple code nodes). */\n\
         declare const input: {\n",
    );
    if let Some(helpers) = by_receiver.get("input") {
        for spec in helpers {
            emit_member(&mut out, "  ", spec, false, false);
        }
    }
    out.push_str("};\n\n");
    out.push_str("/** Raw input parameter values passed into the script. */\ndeclare const inputs: Record<string, any>;\n\n");

    // 4. Top-level global functions (`preview`, `progress`, `ask`, etc.)
    if let Some(globals) = by_receiver.get("global") {
        for spec in globals {
            if spec.kind == ApiEntryKind::Function {
                write_jsdoc(&mut out, "", spec);
                let params = format_params(spec.params, spec.options);
                let ret = sanitize_ts_type(spec.returns, "any");
                let _ = writeln!(out, "declare function {}({params}): {ret};\n", spec.name);
            }
        }
    }

    out
}

/// Emit human-readable Markdown API reference (`REFERENCE.md`) from `flow-api-spec`.
pub fn emit_reference() -> String {
    let mut out = String::with_capacity(64 * 1024);
    out.push_str(
        "# OpenSchematic Scripts API Reference\n\n\
         > Auto-generated from FlowNodes `flow-api-spec` (same runtime as openschematic.org).\n\n",
    );

    out.push_str("## Run Limits\n\n| Limit | Default | Guidance |\n|---|---|---|\n");
    for (name, limit, tip) in RUN_LIMITS {
        let _ = writeln!(out, "| {name} | {limit} | {tip} |");
    }
    out.push_str("\n## Expression Language (`Field.expr` & `Build.fillExpr`)\n\n```\n");
    out.push_str(EXPRESSION_LANGUAGE_DOC);
    out.push_str("\n```\n\n");

    for &cat in ApiCategory::ALL {
        let entries: Vec<&ApiSpec> = API_SPECS.iter().filter(|s| s.category == cat).collect();
        if entries.is_empty() {
            continue;
        }
        let _ = writeln!(out, "## {}\n", cat.label());
        for spec in entries {
            let _ = writeln!(out, "### `{}`\n", spec.display_title());
            let _ = writeln!(out, "```ts\n{}\n```\n", spec.signature);
            let _ = writeln!(out, "{}\n", spec.summary);
            if !spec.details.is_empty() {
                let _ = writeln!(out, "{}\n", spec.details);
            }
            if !spec.params.is_empty() {
                out.push_str("**Parameters:**\n");
                for p in spec.params {
                    let def = p
                        .default
                        .map(|d| format!(" (default: `{d}`)"))
                        .unwrap_or_default();
                    let _ = writeln!(out, "- `{}`: `{}`{def} — {}", p.name, p.type_str, p.doc);
                }
                out.push('\n');
            }
            if !spec.options.is_empty() {
                out.push_str("**Options:**\n");
                for o in spec.options {
                    let def = o
                        .default
                        .map(|d| format!(" (default: `{d}`)"))
                        .unwrap_or_default();
                    let _ = writeln!(out, "- `{}`: `{}`{def} — {}", o.name, o.type_str, o.doc);
                }
                out.push('\n');
            }
            if !spec.errors.is_empty() {
                let _ = writeln!(out, "**Limits / Errors:** {}\n", spec.errors);
            }
            if !spec.example.is_empty() {
                let _ = writeln!(out, "```ts\n{}\n```\n", spec.example);
            }
        }
    }

    if !SCRIPT_GUIDES.is_empty() {
        out.push_str("## Guides\n\n");
        for guide in SCRIPT_GUIDES {
            let _ = writeln!(out, "### {}\n\n{}\n", guide.title, guide.excerpt);
            for sec in guide.sections {
                let _ = writeln!(out, "#### {}\n", sec.title);
                for block in sec.blocks {
                    match block {
                        GuideBlock::Paragraph(p) => {
                            let _ = writeln!(out, "{p}\n");
                        }
                        GuideBlock::Bullets(items) => {
                            for item in *items {
                                let _ = writeln!(out, "- {item}");
                            }
                            out.push('\n');
                        }
                        GuideBlock::Callout { title, body } => {
                            let _ = writeln!(out, "> **{title}:** {body}\n");
                        }
                        GuideBlock::Code { label, code, .. } => {
                            if !label.is_empty() {
                                let _ = writeln!(out, "*{label}*\n");
                            }
                            let _ = writeln!(out, "```ts\n{code}\n```\n");
                        }
                        GuideBlock::Image { caption, .. } => {
                            if !caption.is_empty() {
                                let _ = writeln!(out, "*({caption})*\n");
                            }
                        }
                    }
                }
            }
        }
    }

    out
}

fn emit_member(
    out: &mut String,
    indent: &str,
    spec: &ApiSpec,
    is_static: bool,
    is_class: bool,
) {
    write_jsdoc(out, indent, spec);
    let static_kw = if is_static && is_class { "static " } else { "" };
    match spec.kind {
        ApiEntryKind::Constant | ApiEntryKind::Property => {
            let ty = sanitize_ts_type(spec.returns, "any");
            let _ = writeln!(out, "{indent}{static_kw}readonly {}: {ty};", spec.name);
        }
        _ => {
            let params = format_params(spec.params, spec.options);
            let ret = infer_return_type(spec);
            let _ = writeln!(out, "{indent}{static_kw}{}({params}): {ret};", spec.name);
        }
    }
}

fn write_jsdoc(out: &mut String, indent: &str, spec: &ApiSpec) {
    let _ = writeln!(out, "{indent}/**");
    let _ = writeln!(out, "{indent} * {}", escape_jsdoc(spec.summary));
    if !spec.details.is_empty() {
        let _ = writeln!(out, "{indent} *");
        for line in spec.details.lines() {
            let _ = writeln!(out, "{indent} * {}", escape_jsdoc(line));
        }
    }
    if !spec.errors.is_empty() {
        let _ = writeln!(out, "{indent} * @remarks {}", escape_jsdoc(spec.errors));
    }
    let _ = writeln!(out, "{indent} */");
}

fn escape_jsdoc(text: &str) -> String {
    text.replace("*/", "*\\/")
}

fn format_params(params: &[ParamSpec], options: &[OptionSpec]) -> String {
    if params.is_empty() {
        return String::new();
    }
    let mut parts = Vec::with_capacity(params.len());
    let mut seen_optional = false;
    for (idx, p) in params.iter().enumerate() {
        let is_rest = p.name.starts_with("...");
        let raw_name = p.name.trim_start_matches("...");
        let optional = !is_rest && (p.default.is_some() || seen_optional || p.name.ends_with('?'));
        if optional {
            seen_optional = true;
        }
        // Grouped coordinate params like "x, y, z" or "x1, y1, z1" expand to individual TS parameters.
        if !is_rest && raw_name.contains(',') {
            let elem_ty = sanitize_ts_type(p.type_str, "number");
            for piece in raw_name.split(',') {
                let clean = sanitize_ident(piece);
                if optional {
                    parts.push(format!("{clean}?: {elem_ty}"));
                } else {
                    parts.push(format!("{clean}: {elem_ty}"));
                }
            }
            continue;
        }
        let clean_name = sanitize_ident(raw_name);
        let is_last = idx + 1 == params.len();
        let ty = if is_last && !options.is_empty() && (clean_name == "opts" || clean_name == "options" || p.type_str.contains("Options") || p.type_str.starts_with('{')) {
            format_options_type(options, p.type_str)
        } else {
            sanitize_ts_type(p.type_str, "any")
        };
        if is_rest {
            let rest_ty = if ty.ends_with("[]") || ty.starts_with("Array<") {
                ty
            } else {
                format!("({ty})[]")
            };
            parts.push(format!("...{clean_name}: {rest_ty}"));
        } else if optional {
            parts.push(format!("{clean_name}?: {ty}"));
        } else {
            parts.push(format!("{clean_name}: {ty}"));
        }
    }
    parts.join(", ")
}

fn format_options_type(options: &[OptionSpec], fallback: &str) -> String {
    let mut fields = Vec::with_capacity(options.len() + 1);
    for o in options {
        let key = sanitize_ident(o.name);
        let ty = sanitize_ts_type(o.type_str, "any");
        fields.push(format!("{key}?: {ty}"));
    }
    fields.push("[key: string]: any".to_owned());
    let obj = format!("{{ {} }}", fields.join("; "));
    if fallback.contains('|') {
        // Preserve union primitives like `opts?: { ... } | number | string | boolean`
        let extras: Vec<String> = fallback
            .split('|')
            .map(str::trim)
            .filter(|part| !part.starts_with('{') && !part.contains("Options"))
            .map(|part| sanitize_ts_type(part, "any"))
            .collect();
        if !extras.is_empty() {
            return format!("{obj} | {}", extras.join(" | "));
        }
    }
    obj
}

fn infer_return_type(spec: &ApiSpec) -> String {
    // Prefer return type from `signature` if it has a clean `: ReturnType` tail.
    if let Some(close_paren) = spec.signature.rfind(')') {
        let after = spec.signature[close_paren + 1..].trim();
        if let Some(rest) = after.strip_prefix(':') {
            let candidate = rest.trim();
            if !candidate.is_empty() {
                return sanitize_ts_type(candidate, "any");
            }
        }
    }
    sanitize_ts_type(spec.returns, "any")
}

fn sanitize_ident(raw: &str) -> String {
    let s = raw.trim().trim_end_matches('?');
    let mut out = String::with_capacity(s.len());
    for (i, ch) in s.chars().enumerate() {
        if ch.is_ascii_alphanumeric() || ch == '_' || ch == '$' {
            if i == 0 && ch.is_ascii_digit() {
                out.push('_');
            }
            out.push(ch);
        } else {
            out.push('_');
        }
    }
    if out.is_empty() {
        return "arg".to_owned();
    }
    match out.as_str() {
        "default" | "in" | "class" | "function" | "return" | "var" | "let" | "const" => {
            format!("{out}_")
        }
        _ => out,
    }
}

fn sanitize_ts_type(raw: &str, fallback: &str) -> String {
    let mut t = raw.trim().to_owned();
    if t.is_empty() {
        return fallback.to_owned();
    }
    // Strip trailing prose annotations like " in [0, 1)" or " (same handle)"
    if let Some(pos) = t.find(" in [") {
        t.truncate(pos);
        t = t.trim().to_owned();
    }
    if t.ends_with(')')
        && !t.contains("=>")
        && let Some(open) = t.rfind(" (")
    {
        t.truncate(open);
        t = t.trim().to_owned();
    }
    t = t
        .replace("[x1,y1,z1,x2,y2,z2]", "Bounds3D")
        .replace("[x1, y1, z1, x2, y2, z2]", "Bounds3D")
        .replace("[x,y,z]", "[number, number, number]")
        .replace("[x, y, z]", "[number, number, number]")
        .replace("[r, g, b]", "[number, number, number]")
        .replace("[r,g,b]", "[number, number, number]");
    if t == "[number×6]" || t == "[number x 6]" {
        return "Bounds3D".to_owned();
    }
    if t.starts_with('[') && t.ends_with(']') {
        let inner = &t[1..t.len() - 1];
        if inner.contains("x,") || inner.contains("x, ") {
            return "[number, number, number]".to_owned();
        }
    }
    if t.contains("Build class") || t.contains("Field class") || t.contains("class ") {
        return "any".to_owned();
    }
    if t.contains('…') || t.contains("...") || t.contains('—') {
        return "any".to_owned();
    }
    // Replace untyped `{ a?, b? }` property shorthands while preserving nested `<...>`, `[...]`, `{...}`
    if t.starts_with('{') && t.ends_with('}') {
        let inner = t[1..t.len() - 1].trim();
        if inner.is_empty() {
            return "Record<string, any>".to_owned();
        }
        let mut props = Vec::new();
        for piece in split_top_level(inner) {
            let p = piece.trim();
            if p.is_empty() {
                continue;
            }
            if let Some((k, v)) = p.split_once(':') {
                let key = k.trim();
                let val = sanitize_ts_type(v, "any");
                props.push(format!("{key}: {val}"));
            } else {
                let key = sanitize_ident(p);
                props.push(format!("{key}?: any"));
            }
        }
        return format!("{{ {} }}", props.join("; "));
    }
    // If the string looks like English prose (many spaces without TS operators), fall back to `any`.
    if t.split_whitespace().count() > 3
        && !t.contains('|')
        && !t.contains("=>")
        && !t.contains('<')
        && !t.contains('{')
    {
        return fallback.to_owned();
    }
    t
}

fn split_top_level(input: &str) -> Vec<&str> {
    let mut parts = Vec::new();
    let mut depth = 0i32;
    let mut start = 0usize;
    for (idx, ch) in input.char_indices() {
        match ch {
            '<' | '[' | '(' | '{' => depth += 1,
            '>' | ']' | ')' | '}' => depth = (depth - 1).max(0),
            ',' | ';' if depth == 0 => {
                parts.push(&input[start..idx]);
                start = idx + ch.len_utf8();
            }
            _ => {}
        }
    }
    parts.push(&input[start..]);
    parts
}
