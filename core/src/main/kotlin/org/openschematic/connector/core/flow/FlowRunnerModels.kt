package org.openschematic.connector.core.flow

import com.google.gson.JsonElement
import com.google.gson.JsonObject

/**
 * Output format requested for `FlowValue::Schematic` outputs from `flow-runner`.
 */
enum class FlowSchematicFormat(val wire: String, val extension: String) {
    SCHEM("schem", ".schem"),
    LITEMATIC("litematic", ".litematic"),
    MCSTRUCTURE("mcstructure", ".mcstructure"),
}

/**
 * Execution limits sent to `flow-runner` and enforced by both the OS/allocator ceilings
 * inside `flow-runner` and the Java supervisor backstop.
 */
data class FlowRunLimits(
    val timeoutMs: Long = 15_000L,
    val maxMemoryMb: Int = 128,
    val maxOutputBytes: Int = 16 * 1024 * 1024,
    val maxBlocks: Int = 2_000_000,
    val maxThreads: Int = 4,
    val javaGraceMarginMs: Long = 2_000L,
) {
    init {
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        require(maxMemoryMb > 0) { "maxMemoryMb must be positive" }
        require(maxOutputBytes > 0) { "maxOutputBytes must be positive" }
        require(maxBlocks > 0) { "maxBlocks must be positive" }
        require(maxThreads > 0) { "maxThreads must be positive" }
        require(javaGraceMarginMs >= 0) { "javaGraceMarginMs must be non-negative" }
    }

    companion object {
        val CLIENT_DEFAULT = FlowRunLimits(
            timeoutMs = 15_000L,
            maxMemoryMb = 256,
            maxOutputBytes = 16 * 1024 * 1024,
            maxBlocks = 2_000_000,
            maxThreads = 4,
            javaGraceMarginMs = 2_000L,
        )

        val SERVER_DEFAULT = FlowRunLimits(
            timeoutMs = 8_000L,
            maxMemoryMb = 128,
            maxOutputBytes = 8 * 1024 * 1024,
            maxBlocks = 500_000,
            maxThreads = 2,
            javaGraceMarginMs = 1_500L,
        )
    }
}

/**
 * Request sent on `flow-runner` stdin, matching the exact OpenSchematic `flow-runner` protocol.
 */
data class FlowRunRequest(
    val documentJson: String,
    val inputs: JsonObject = JsonObject(),
    val schematicFormat: FlowSchematicFormat = FlowSchematicFormat.LITEMATIC,
    val limits: FlowRunLimits = FlowRunLimits(),
    val trace: Boolean = false,
    val dataVersion: Int? = null,
)

data class FlowOutputEntry(
    val name: String,
    val kind: String,
    val file: String? = null,
    val format: String? = null,
    val bytes: Int? = null,
    val data: ByteArray? = null,
    val summary: JsonElement? = null,
    val value: JsonElement? = null,
)

data class FlowRunStats(
    val totalMs: Double,
    val compileMs: Double = 0.0,
    val runMs: Double = 0.0,
    val nodesExecuted: Int = 0,
    val nodesNative: Int = 0,
    val nodesCached: Int = 0,
    val hostBytesUsed: Long = 0L,
    val waveCount: Int = 0,
)

data class FlowRuntimeInfo(
    val workerThreads: Int = 0,
    val peakRustHeapBytes: Long = 0L,
    val osEnforcement: String = "",
)

data class FlowLogEntry(
    val nodeId: String?,
    val level: String,
    val message: String,
)

data class FlowValidationIssue(
    val field: String?,
    val severity: String,
    val message: String,
)

/**
 * Per-node execution trace entry returned when `trace = true`.
 * `value` is a summary of what the node produced (capped at 16 KiB by `flow-engine`).
 */
data class FlowNodeTrace(
    val nodeId: String,
    val nodeType: String,
    val label: String,
    val status: String,
    val ms: Double,
    val cached: Boolean,
    val nativeFastPath: Boolean,
    val value: JsonElement? = null,
    val error: String? = null,
)

/**
 * Normalized input parameter declared by a Format 3 flow (`input` node or `input.*` call).
 */
data class FlowInputField(
    val name: String,
    val label: String,
    val kind: String,
    val widget: String? = null,
    val description: String? = null,
    val defaultValue: JsonElement? = null,
    val min: Double? = null,
    val max: Double? = null,
    val step: Double? = null,
    val integer: Boolean = false,
    val options: List<String> = emptyList(),
    val optionLabels: Map<String, String> = emptyMap(),
    val required: Boolean = false,
)

data class FlowCodeNodeInfo(
    val id: String,
    val label: String,
    val code: String,
)

data class FlowInspectResult(
    val id: String?,
    val name: String?,
    val nodeCount: Int,
    val scriptCount: Int,
    val inputs: List<FlowInputField>,
    val codeNodes: List<FlowCodeNodeInfo>,
)

data class FlowRunnerVersionInfo(
    val runnerVersion: String,
    val flowEngineRev: String,
    val os: String,
    val arch: String,
)

enum class FlowFailureKind {
    RUNNER_NOT_FOUND,
    RUNNER_BLOCKED,
    INTEGRITY_FAILED,
    INVALID_REQUEST,
    INVALID_GRAPH,
    TIMEOUT,
    CANCELLED,
    MEMORY_LIMIT,
    OUTPUT_TOO_LARGE,
    VALIDATION_ERROR,
    SCRIPT_ERROR,
    COMPILE_ERROR,
    CYCLE_DETECTED,
    LIMIT_EXCEEDED,
    ASSET_ERROR,
    EXPORT_ERROR,
    ENGINE_ERROR,
    CRASHED,
    IO_ERROR;

    companion object {
        fun fromErrorCode(code: String?): FlowFailureKind = when (code?.trim()?.lowercase()) {
            "timeout" -> TIMEOUT
            "cancelled" -> CANCELLED
            "memory_limit" -> MEMORY_LIMIT
            "output_too_large" -> OUTPUT_TOO_LARGE
            "validation_error" -> VALIDATION_ERROR
            "script_error" -> SCRIPT_ERROR
            "compile_error" -> COMPILE_ERROR
            "cycle_detected" -> CYCLE_DETECTED
            "limit_exceeded" -> LIMIT_EXCEEDED
            "asset_error" -> ASSET_ERROR
            "export_error" -> EXPORT_ERROR
            "invalid_graph" -> INVALID_GRAPH
            "invalid_request" -> INVALID_REQUEST
            "integrity_failed" -> INTEGRITY_FAILED
            "runner_blocked" -> RUNNER_BLOCKED
            else -> ENGINE_ERROR
        }
    }
}

sealed interface FlowRunResult {
    data class Success(
        val outputs: List<FlowOutputEntry>,
        val stats: FlowRunStats?,
        val logs: List<FlowLogEntry>,
        val validationIssues: List<FlowValidationIssue>,
        val trace: List<FlowNodeTrace>? = null,
        val runtime: FlowRuntimeInfo? = null,
        val rawJson: JsonObject,
    ) : FlowRunResult {
        fun firstSchematic(): FlowOutputEntry? = outputs.firstOrNull { it.kind == "schematic" && it.data != null }
    }

    data class Failure(
        val kind: FlowFailureKind,
        val message: String,
        val errorCode: String? = null,
        val nodeId: String? = null,
        val validationIssues: List<FlowValidationIssue> = emptyList(),
        val exitCode: Int? = null,
        val stderr: String? = null,
    ) : FlowRunResult
}
