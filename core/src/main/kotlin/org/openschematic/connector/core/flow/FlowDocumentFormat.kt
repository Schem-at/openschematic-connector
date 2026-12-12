package org.openschematic.connector.core.flow

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Handles both canonical Format 3 `.flow.json` documents and single-file `.flow.ts` scripts.
 *
 * When a `flow-runner` binary is available, `.flow.ts` wrapping delegates to `flow-runner --wrap-ts`,
 * which uses `flow-engine`'s own `oxc` AST extractor so the resulting Format 3 JSON matches pasting
 * the script into the openschematic.org editor identically. A pure-Kotlin fallback handles offline
 * inspection when no local runner is available (e.g. remote website-run fallback).
 */
object FlowDocumentFormat {
    const val EXT_JSON = ".flow.json"
    const val EXT_TS = ".flow.ts"

    private val prettyGson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    fun isScriptFile(path: Path): Boolean {
        val name = path.fileName?.toString()?.lowercase() ?: return false
        if (name.startsWith(".")) return false
        return name.endsWith(EXT_JSON) || name.endsWith(EXT_TS)
    }

    fun isTypeScriptFile(path: Path): Boolean =
        path.fileName?.toString()?.lowercase()?.endsWith(EXT_TS) == true

    fun defaultDisplayName(path: Path): String {
        val raw = path.fileName?.toString() ?: "Script"
        val stem = raw
            .removeSuffix(EXT_JSON)
            .removeSuffix(EXT_TS)
            .removeSuffix(".json")
            .removeSuffix(".ts")
        return stem.replace(Regex("[-_]+"), " ")
            .trim()
            .replaceFirstChar { it.uppercase() }
            .ifEmpty { "Script" }
    }

    /**
     * Loads a `.flow.json` or `.flow.ts` file into a canonical Format 3 JSON string.
     */
    fun loadAsFormat3Json(path: Path, runner: FlowRunnerProcess? = null): String {
        val raw = Files.readString(path, StandardCharsets.UTF_8)
        return if (isTypeScriptFile(path)) {
            wrapTypeScript(raw, defaultDisplayName(path), runner)
        } else {
            raw
        }
    }

    /**
     * Wraps a single-file TypeScript script into canonical Format 3 JSON.
     * Uses `flow-runner --wrap-ts` (`flow-engine`'s `oxc` contract extractor) when available,
     * falling back to regex extraction matching `input.<method>(...)` calls.
     */
    fun wrapTypeScript(
        source: String,
        defaultName: String,
        runner: FlowRunnerProcess? = null,
    ): String {
        runner?.wrapTypeScript(source, defaultName)?.let { return it }
        return wrapTypeScriptFallback(source, defaultName)
    }

    /**
     * Extracts normalized input fields from a Format 3 JSON document.
     * Uses `flow-runner --inspect` when available, falling back to pure-Kotlin JSON parsing.
     */
    fun inspectDocument(documentJson: String, runner: FlowRunnerProcess? = null): FlowInspectResult {
        runner?.inspect(documentJson)?.let { return it }
        return inspectDocumentFallback(documentJson)
    }

    /**
     * Returns true when a Format 3 JSON document has multiple code/logic nodes (a true node graph)
     * rather than a single wrapped script.
     */
    fun isMultiNodeFlow(documentJson: String): Boolean = extractSingleScriptSource(documentJson) == null

    /**
     * Counts non-constant `input` / `file_input` nodes in a Format 3 JSON document.
     */
    fun countInputNodes(documentJson: String): Int = runCatching {
        val root = JsonParser.parseString(documentJson).asJsonObject
        val nodes = root.getAsJsonArray("nodes") ?: return 0
        var count = 0
        for (el in nodes) {
            if (!el.isJsonObject) continue
            val n = el.asJsonObject
            val type = n.get("type")?.asString ?: continue
            if (type == "input" || type == "file_input") {
                val isConst = n.getAsJsonObject("data")?.get("isConstant")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
                if (!isConst) count++
            }
        }
        count
    }.getOrDefault(0)

    /**
     * Extracts the single code node's TypeScript source if a Format 3 document is a single-script flow
     * (so pulling from the website can optionally save as `.flow.ts`). Returns null for multi-node graphs.
     */
    fun extractSingleScriptSource(documentJson: String): String? = runCatching {
        val root = JsonParser.parseString(documentJson).asJsonObject
        val nodes = root.getAsJsonArray("nodes") ?: return null
        var codeText: String? = null
        var codeCount = 0
        for (el in nodes) {
            if (!el.isJsonObject) continue
            val n = el.asJsonObject
            val type = n.get("type")?.asString ?: continue
            when (type) {
                "code", "script" -> {
                    codeCount++
                    val data = n.getAsJsonObject("data")
                    codeText = data?.get("code")?.asString ?: data?.get("script")?.asString
                }
                "input", "file_input", "output", "frame", "comment" -> {}
                else -> return null
            }
        }
        if (codeCount == 1) codeText else null
    }.getOrNull()

    /**
     * Replaces the single code node's TypeScript source inside a single-script Format 3 JSON
     * document, preserving all other nodes, edges, and metadata. Returns null for multi-node graphs.
     */
    fun replaceSingleScriptSource(documentJson: String, newSource: String): String? = runCatching {
        val root = JsonParser.parseString(documentJson).asJsonObject
        val nodes = root.getAsJsonArray("nodes") ?: return null
        var targetData: JsonObject? = null
        var codeCount = 0
        for (el in nodes) {
            if (!el.isJsonObject) continue
            val n = el.asJsonObject
            val type = n.get("type")?.asString ?: continue
            when (type) {
                "code", "script" -> {
                    codeCount++
                    targetData = n.getAsJsonObject("data")
                }
                "input", "file_input", "output", "frame", "comment" -> {}
                else -> return null
            }
        }
        val data = targetData ?: return null
        if (codeCount != 1) return null
        if (data.has("code") || !data.has("script")) {
            data.addProperty("code", newSource)
        } else {
            data.addProperty("script", newSource)
        }
        prettyGson.toJson(root)
    }.getOrNull()

    /**
     * Extracts 1-based `(line, column)` from a flow-engine / TypeScript / QuickJS error message,
     * or null when no location is present.
     */
    fun extractErrorLocation(message: String): Pair<Int, Int>? {
        val lineColWords = Regex("""\bline\s+(\d+)(?::(\d+)|\s*,\s*(?:col(?:umn)?\s*)?(\d+))?""", RegexOption.IGNORE_CASE)
            .find(message)
        if (lineColWords != null) {
            val line = lineColWords.groupValues[1].toIntOrNull()
            if (line != null && line >= 1) {
                val col = (lineColWords.groupValues.getOrNull(2)?.toIntOrNull()
                    ?: lineColWords.groupValues.getOrNull(3)?.toIntOrNull()
                    ?: 1).coerceAtLeast(1)
                return line to col
            }
        }
        val colonLineCol = Regex(""":(\d+):(\d+)\b""").find(message)
        if (colonLineCol != null) {
            val line = colonLineCol.groupValues[1].toIntOrNull()
            if (line != null && line >= 1) {
                val col = colonLineCol.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
                return line to col
            }
        }
        return null
    }

    fun prettyPrintJson(json: String): String = runCatching {
        prettyGson.toJson(JsonParser.parseString(json))
    }.getOrElse { json }

    internal fun wrapTypeScriptFallback(source: String, defaultName: String): String {
        var name = defaultName
        var description: String? = null
        for (line in source.lineSequence().take(12)) {
            val trimmed = line.trim()
            if (trimmed.startsWith("// @flow ")) {
                val rest = trimmed.removePrefix("// @flow ").trim()
                if (rest.startsWith("name:")) {
                    rest.removePrefix("name:").trim().takeIf { it.isNotEmpty() }?.let { name = it }
                } else if (rest.startsWith("description:")) {
                    rest.removePrefix("description:").trim().takeIf { it.isNotEmpty() }?.let { description = it }
                }
            }
        }

        val inputs = extractInputCallsFromTs(source)
        val nodes = JsonArray()
        val edges = JsonArray()
        val ifaceInputs = JsonArray()

        inputs.forEachIndexed { idx, field ->
            val typeObj = buildFlowTypeJson(field)
            nodes.add(
                JsonObject().apply {
                    addProperty("id", field.name)
                    addProperty("type", "input")
                    add("position", JsonObject().apply {
                        addProperty("x", 20)
                        addProperty("y", 40 + idx * 140)
                    })
                    add("data", JsonObject().apply {
                        add("field", JsonObject().apply {
                            addProperty("name", field.name)
                            addProperty("label", field.label)
                            add("type", typeObj)
                            addProperty("required", false)
                        })
                    })
                },
            )
            edges.add(
                JsonObject().apply {
                    addProperty("id", "e-in-${field.name}")
                    addProperty("source", field.name)
                    addProperty("sourceHandle", "output")
                    addProperty("target", "code")
                    addProperty("targetHandle", field.name)
                },
            )
            ifaceInputs.add(JsonObject().apply { addProperty("field", field.name) })
        }

        nodes.add(
            JsonObject().apply {
                addProperty("id", "code")
                addProperty("type", "code")
                add("position", JsonObject().apply {
                    addProperty("x", 380)
                    addProperty("y", 80)
                })
                add("data", JsonObject().apply {
                    addProperty("label", name)
                    addProperty("code", source)
                })
            },
        )
        nodes.add(
            JsonObject().apply {
                addProperty("id", "out-schematic")
                addProperty("type", "output")
                add("position", JsonObject().apply {
                    addProperty("x", 860)
                    addProperty("y", 40)
                })
                add("data", JsonObject().apply {
                    addProperty("label", "schematic")
                    addProperty("dataType", "schematic")
                })
            },
        )
        edges.add(
            JsonObject().apply {
                addProperty("id", "e-out-schematic")
                addProperty("source", "code")
                addProperty("sourceHandle", "schematic")
                addProperty("target", "out-schematic")
                addProperty("targetHandle", "input")
            },
        )

        val root = JsonObject().apply {
            addProperty("format", 3)
            addProperty("name", name)
            addProperty("version", "1.0.0")
            add("metadata", JsonObject().apply {
                description?.let { addProperty("description", it) }
            })
            add("nodes", nodes)
            add("edges", edges)
            add("interface", JsonObject().apply {
                addProperty("version", 1)
                add("inputs", ifaceInputs)
                add("outputs", JsonArray().apply {
                    add(JsonObject().apply { addProperty("field", "out-schematic") })
                })
            })
        }
        return root.toString()
    }

    internal fun inspectDocumentFallback(documentJson: String): FlowInspectResult {
        val root = runCatching { JsonParser.parseString(documentJson).asJsonObject }.getOrNull()
            ?: return FlowInspectResult(null, null, 0, 0, emptyList(), emptyList())

        val nodes = root.getAsJsonArray("nodes") ?: JsonArray()
        val inputsByName = LinkedHashMap<String, FlowInputField>()
        val codeNodes = ArrayList<FlowCodeNodeInfo>()

        for (el in nodes) {
            if (!el.isJsonObject) continue
            val n = el.asJsonObject
            val id = n.get("id")?.takeIf { !it.isJsonNull }?.asString ?: ""
            val type = n.get("type")?.takeIf { !it.isJsonNull }?.asString ?: ""
            val data = n.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
            when (type) {
                "input", "file_input" -> {
                    if (data?.get("isConstant")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) continue
                    val fieldObj = data?.get("field")?.takeIf { it.isJsonObject }?.asJsonObject ?: data
                    val name = fieldObj?.get("name")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: id.takeIf { it.isNotBlank() }
                        ?: continue
                    val typeObj = fieldObj?.get("type")?.takeIf { it.isJsonObject }?.asJsonObject
                    val kind = typeObj?.get("kind")?.takeIf { it.isJsonPrimitive }?.asString ?: "any"
                    val options = (typeObj?.get("options")?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray())
                        .mapNotNull { it.takeIf { p -> p.isJsonPrimitive }?.asString }
                    val optionLabels = LinkedHashMap<String, String>()
                    typeObj?.get("labels")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.forEach { (k, v) ->
                        if (v.isJsonPrimitive) optionLabels[k] = v.asString
                    }
                    val defVal = fieldObj?.get("default")?.takeIf { !it.isJsonNull }
                        ?: typeObj?.get("default")?.takeIf { !it.isJsonNull }
                    inputsByName.putIfAbsent(
                        name,
                        FlowInputField(
                            name = name,
                            label = fieldObj?.get("label")?.takeIf { it.isJsonPrimitive }?.asString
                                ?: prettifyName(name),
                            kind = kind,
                            widget = typeObj?.get("widget")?.takeIf { it.isJsonPrimitive }?.asString,
                            description = fieldObj?.get("description")?.takeIf { it.isJsonPrimitive }?.asString,
                            defaultValue = defVal,
                            min = typeObj?.get("min")?.takeIf { it.isJsonPrimitive }?.asDouble,
                            max = typeObj?.get("max")?.takeIf { it.isJsonPrimitive }?.asDouble,
                            step = typeObj?.get("step")?.takeIf { it.isJsonPrimitive }?.asDouble,
                            integer = typeObj?.get("integer")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
                            options = options,
                            optionLabels = optionLabels,
                            required = fieldObj?.get("required")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
                        ),
                    )
                }
                "code", "script" -> {
                    val code = data?.get("code")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: data?.get("script")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: ""
                    val label = data?.get("label")?.takeIf { it.isJsonPrimitive }?.asString ?: id
                    codeNodes += FlowCodeNodeInfo(id, label, code)
                }
            }
        }

        // If no explicit input nodes exist, extract `input.*` declarations from code nodes.
        if (inputsByName.isEmpty()) {
            for (cn in codeNodes) {
                for (f in extractInputCallsFromTs(cn.code)) {
                    inputsByName.putIfAbsent(f.name, f)
                }
            }
        }

        return FlowInspectResult(
            id = root.get("id")?.takeIf { it.isJsonPrimitive }?.asString,
            name = root.get("name")?.takeIf { it.isJsonPrimitive }?.asString,
            nodeCount = nodes.size(),
            scriptCount = codeNodes.size,
            inputs = inputsByName.values.toList(),
            codeNodes = codeNodes,
        )
    }

    private val INPUT_CALL_RE = Regex(
        """\binput\.(slider|number|int|float|text|string|toggle|bool|boolean|choice|select|block|palette|username)\s*\(\s*['"]([^'"]+)['"](?:\s*,\s*([^)]*))?\)""",
    )

    private fun extractInputCallsFromTs(source: String): List<FlowInputField> {
        val out = LinkedHashMap<String, FlowInputField>()
        for (m in INPUT_CALL_RE.findAll(source)) {
            val method = m.groupValues[1]
            val name = m.groupValues[2].trim()
            if (name.isEmpty() || out.containsKey(name)) continue
            val rest = m.groupValues[3].trim()
            val field = when (method) {
                "slider", "number", "int", "float" -> {
                    val min = extractNumberProp(rest, "min")
                    val max = extractNumberProp(rest, "max")
                    val step = extractNumberProp(rest, "step")
                    val def = extractNumberProp(rest, "default") ?: rest.toDoubleOrNull() ?: min ?: 0.0
                    FlowInputField(
                        name = name,
                        label = prettifyName(name),
                        kind = "number",
                        widget = if (method == "slider") "slider" else null,
                        defaultValue = JsonPrimitive(def),
                        min = min,
                        max = max,
                        step = step,
                        integer = method == "int" || (step != null && step == 1.0),
                    )
                }
                "toggle", "bool", "boolean" -> {
                    val def = rest.contains("true")
                    FlowInputField(
                        name = name,
                        label = prettifyName(name),
                        kind = "boolean",
                        defaultValue = JsonPrimitive(def),
                    )
                }
                "block" -> {
                    val def = extractQuotedDefault(rest) ?: "minecraft:stone"
                    FlowInputField(
                        name = name,
                        label = prettifyName(name),
                        kind = "block",
                        defaultValue = JsonPrimitive(def),
                    )
                }
                "choice", "select" -> {
                    val opts = Regex("""['"]([^'"]+)['"]""").findAll(rest).map { it.groupValues[1] }.toList()
                    val listOpts = if (opts.size > 1 && rest.contains("]")) {
                        val bracket = rest.substringAfter("[").substringBefore("]")
                        Regex("""['"]([^'"]+)['"]""").findAll(bracket).map { it.groupValues[1] }.toList()
                    } else {
                        opts
                    }
                    val def = if (rest.contains("]")) {
                        val after = rest.substringAfter("]")
                        Regex("""['"]([^'"]+)['"]""").find(after)?.groupValues?.get(1) ?: listOpts.firstOrNull()
                    } else {
                        listOpts.firstOrNull()
                    }
                    FlowInputField(
                        name = name,
                        label = prettifyName(name),
                        kind = "enum",
                        options = listOpts,
                        defaultValue = def?.let(::JsonPrimitive),
                    )
                }
                "palette" -> FlowInputField(
                    name = name,
                    label = prettifyName(name),
                    kind = "palette",
                    defaultValue = JsonPrimitive(extractQuotedDefault(rest) ?: "solid"),
                )
                else -> FlowInputField(
                    name = name,
                    label = prettifyName(name),
                    kind = "string",
                    defaultValue = JsonPrimitive(extractQuotedDefault(rest) ?: ""),
                )
            }
            out[name] = field
        }
        return out.values.toList()
    }

    private fun extractNumberProp(text: String, prop: String): Double? =
        Regex("""\b$prop\s*:\s*(-?\d+(?:\.\d+)?)""").find(text)?.groupValues?.get(1)?.toDoubleOrNull()

    private fun extractQuotedDefault(text: String): String? =
        Regex("""\bdefault\s*:\s*['"]([^'"]*)['"]""").find(text)?.groupValues?.get(1)
            ?: Regex("""^['"]([^'"]*)['"]""").find(text.trim())?.groupValues?.get(1)

    private fun buildFlowTypeJson(field: FlowInputField): JsonObject = JsonObject().apply {
        addProperty("kind", field.kind)
        field.widget?.let { addProperty("widget", it) }
        field.min?.let { addProperty("min", it) }
        field.max?.let { addProperty("max", it) }
        field.step?.let { addProperty("step", it) }
        if (field.integer) addProperty("integer", true)
        if (field.options.isNotEmpty()) {
            add("options", JsonArray().apply { field.options.forEach(::add) })
        }
        field.defaultValue?.let { add("default", it) }
    }

    private fun prettifyName(raw: String): String =
        raw.replace('_', ' ').replace('-', ' ').trim().replaceFirstChar { it.uppercase() }
}
