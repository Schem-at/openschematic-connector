package org.openschematic.connector.core.flow

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Handle to an active `flow-runner` subprocess invocation.
 */
class FlowRunHandle internal constructor(
    val runId: Long,
    val future: CompletableFuture<FlowRunResult>,
    private val cancelled: AtomicBoolean,
    private val processRef: AtomicReference<Process?>,
) {
    val isCancelled: Boolean get() = cancelled.get()

    fun pidOrNull(): Long? = runCatching { processRef.get()?.pid() }.getOrNull()

    /**
     * Forcibly terminates the `flow-runner` subprocess (and any descendants) immediately.
     */
    fun cancel(): Boolean {
        val newlyCancelled = cancelled.compareAndSet(false, true)
        val proc = processRef.get()
        if (proc != null) {
            destroyTreeForcibly(proc)
        }
        return newlyCancelled
    }

    internal companion object {
        fun destroyTreeForcibly(proc: Process) {
            runCatching {
                proc.descendants().forEach { child ->
                    runCatching { child.destroyForcibly() }
                }
            }
            runCatching { proc.destroyForcibly() }
        }
    }
}

/**
 * Executes one Format 3 flow per `flow-runner` subprocess using the exact OpenSchematic
 * stdin/stdout JSON + positional output directory protocol (`flow-engine` 69b366f / v0.3+).
 *
 * When [preStartVerifier] is supplied (always for JAR-bundled runners), the executable's SHA-256
 * is verified against the hash baked into the JAR immediately before EVERY start.
 */
class FlowRunnerProcess(
    private val executablePath: Path,
    private val preStartVerifier: ((Path) -> String?)? = null,
) {
    companion object {
        private const val MAX_STDOUT_BYTES = 8 * 1024 * 1024
        private const val MAX_STDERR_BYTES = 256 * 1024
        private const val MEMORY_LIMIT_EXIT_CODE = 137
        private const val SIGXCPU_EXIT_CODE = 152

        internal fun scrubEnvironment(env: MutableMap<String, String>) {
            val allowed = setOf("PATH", "SYSTEMROOT", "WINDIR", "TEMP", "TMP", "TMPDIR", "LANG", "LC_ALL")
            val kept = LinkedHashMap<String, String>()
            for ((k, v) in env) {
                if (k.uppercase() in allowed) {
                    kept[k] = v
                }
            }
            env.clear()
            env.putAll(kept)
        }

        internal fun parseVersionOutput(stdout: String): FlowRunnerVersionInfo? = runCatching {
            val line = stdout.lineSequence().lastOrNull { it.isNotBlank() }?.trim() ?: return null
            val obj = JsonParser.parseString(line).asJsonObject
            if (obj.get("ok")?.takeIf { !it.isJsonNull }?.asBoolean != true) return null
            FlowRunnerVersionInfo(
                runnerVersion = obj.get("runner_version")?.asString ?: "0.2.0",
                flowEngineRev = obj.get("flow_engine_rev")?.asString ?: "unknown",
                os = obj.get("os")?.asString ?: "unknown",
                arch = obj.get("arch")?.asString ?: "unknown",
            )
        }.getOrNull()
    }

    /**
     * Runs [request] synchronously on the calling thread, returning the result.
     */
    fun runBlocking(request: FlowRunRequest): FlowRunResult =
        executeInternal(request, AtomicBoolean(false), AtomicReference(null))

    /**
     * Starts [request] asynchronously on a dedicated daemon supervisor thread and returns a
     * cancellable [FlowRunHandle].
     */
    fun start(request: FlowRunRequest, runId: Long = 0L): FlowRunHandle {
        val future = CompletableFuture<FlowRunResult>()
        val cancelled = AtomicBoolean(false)
        val processRef = AtomicReference<Process?>(null)
        val handle = FlowRunHandle(runId, future, cancelled, processRef)

        val worker = Thread(
            {
                try {
                    val result = executeInternal(request, cancelled, processRef)
                    future.complete(result)
                } catch (t: Throwable) {
                    future.complete(
                        FlowRunResult.Failure(
                            kind = FlowFailureKind.IO_ERROR,
                            message = "Unexpected error running flow-runner: ${t.message ?: t.javaClass.simpleName}",
                        ),
                    )
                }
            },
            "osc-flow-supervisor-$runId",
        ).apply {
            isDaemon = true
            priority = (Thread.MIN_PRIORITY + 1).coerceAtMost(Thread.NORM_PRIORITY)
        }
        worker.start()
        return handle
    }

    /**
     * Inspects a Format 3 flow JSON document using `flow-runner --inspect` without executing any code.
     */
    fun inspect(documentJson: String): FlowInspectResult? {
        val out = runUtility("--inspect", stdin = documentJson.toByteArray(StandardCharsets.UTF_8), timeoutSeconds = 5)
            ?: return null
        return runCatching {
            val line = out.lineSequence().lastOrNull { it.isNotBlank() }?.trim() ?: return null
            val root = JsonParser.parseString(line).asJsonObject
            if (root.get("ok")?.takeIf { !it.isJsonNull }?.asBoolean != true) return null
            val inputs = (root.getAsJsonArray("inputs") ?: JsonArray()).mapNotNull { el ->
                if (!el.isJsonObject) return@mapNotNull null
                parseInputField(el.asJsonObject)
            }
            val codeNodes = (root.getAsJsonArray("code_nodes") ?: JsonArray()).mapNotNull { el ->
                if (!el.isJsonObject) return@mapNotNull null
                val o = el.asJsonObject
                FlowCodeNodeInfo(
                    id = o.string("id") ?: "",
                    label = o.string("label") ?: "",
                    code = o.string("code") ?: "",
                )
            }
            FlowInspectResult(
                id = root.string("id"),
                name = root.string("name"),
                nodeCount = root.int("node_count") ?: 0,
                scriptCount = root.int("script_count") ?: codeNodes.size,
                inputs = inputs,
                codeNodes = codeNodes,
            )
        }.getOrNull()
    }

    /**
     * Wraps a single-file `.flow.ts` script into canonical Format 3 JSON using `flow-engine`'s `oxc` extractor.
     */
    fun wrapTypeScript(source: String, defaultName: String): String? {
        val out = runUtility(
            "--wrap-ts",
            defaultName,
            stdin = source.toByteArray(StandardCharsets.UTF_8),
            timeoutSeconds = 5,
        ) ?: return null
        return runCatching {
            val line = out.lineSequence().lastOrNull { it.isNotBlank() }?.trim() ?: return null
            val root = JsonParser.parseString(line).asJsonObject
            if (root.get("ok")?.takeIf { !it.isJsonNull }?.asBoolean != true) return null
            root.get("document")?.toString()
        }.getOrNull()
    }

    /** Generates `openschematic-flow.d.ts` directly from `flow-api-spec`. */
    fun emitDts(): String? = runUtility("--emit-dts", stdin = null, timeoutSeconds = 5)

    /** Generates `REFERENCE.md` directly from `flow-api-spec`. */
    fun emitReference(): String? = runUtility("--emit-reference", stdin = null, timeoutSeconds = 5)

    private fun runUtility(vararg args: String, stdin: ByteArray?, timeoutSeconds: Long): String? {
        val verifyErr = preStartVerifier?.invoke(executablePath)
        if (verifyErr != null) return null
        if (!FlowRunnerLocator.isUsableExecutable(executablePath)) return null

        val cmd = ArrayList<String>(1 + args.size)
        cmd.add(executablePath.toAbsolutePath().toString())
        cmd.addAll(args)
        val pb = ProcessBuilder(cmd)
        scrubEnvironment(pb.environment())
        return runCatching {
            val proc = pb.start()
            val stdoutFuture = CompletableFuture.supplyAsync { readBounded(proc.inputStream, MAX_STDOUT_BYTES) }
            val stderrFuture = CompletableFuture.supplyAsync { readBounded(proc.errorStream, MAX_STDERR_BYTES) }
            if (stdin != null) {
                runCatching {
                    proc.outputStream.use { out ->
                        out.write(stdin)
                        out.flush()
                    }
                }
            } else {
                runCatching { proc.outputStream.close() }
            }
            if (!proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                FlowRunHandle.destroyTreeForcibly(proc)
                return null
            }
            val bytes = stdoutFuture.get(2, TimeUnit.SECONDS)
            stderrFuture.cancel(true)
            if (proc.exitValue() != 0) return null
            bytes.toUtf8()
        }.getOrNull()
    }

    internal fun executeInternal(
        request: FlowRunRequest,
        cancelled: AtomicBoolean,
        processRef: AtomicReference<Process?>,
    ): FlowRunResult {
        val verifyErr = preStartVerifier?.invoke(executablePath)
        if (verifyErr != null) {
            val kind = if (verifyErr.contains("SHA-256")) FlowFailureKind.INTEGRITY_FAILED else FlowFailureKind.RUNNER_BLOCKED
            return FlowRunResult.Failure(
                kind = kind,
                message = verifyErr,
                errorCode = kind.name.lowercase(),
            )
        }

        if (!FlowRunnerLocator.isUsableExecutable(executablePath)) {
            return FlowRunResult.Failure(
                kind = FlowFailureKind.RUNNER_NOT_FOUND,
                message = "flow-runner binary not found or not executable: $executablePath",
            )
        }

        val documentElement = try {
            JsonParser.parseString(request.documentJson)
        } catch (e: Exception) {
            return FlowRunResult.Failure(
                kind = FlowFailureKind.INVALID_REQUEST,
                message = "Invalid flow document JSON: ${e.message}",
                errorCode = "invalid_request",
            )
        }

        if (cancelled.get()) {
            return FlowRunResult.Failure(
                kind = FlowFailureKind.CANCELLED,
                message = "Flow run cancelled before start.",
                errorCode = "cancelled",
            )
        }

        val payloadJson = buildRequestJson(documentElement, request).toString().toByteArray(StandardCharsets.UTF_8)
        val tempDir = Files.createTempDirectory("osc-flow-run-")
        runCatching {
            Files.setPosixFilePermissions(tempDir, PosixFilePermissions.fromString("rwx------"))
        }

        try {
            val pb = ProcessBuilder(
                executablePath.toAbsolutePath().toString(),
                tempDir.toAbsolutePath().toString(),
            ).directory(tempDir.toFile())

            scrubEnvironment(pb.environment())
            pb.environment()["RAYON_NUM_THREADS"] = request.limits.maxThreads.toString()

            val process = pb.start()
            processRef.set(process)

            if (cancelled.get()) {
                FlowRunHandle.destroyTreeForcibly(process)
                process.waitFor(2, TimeUnit.SECONDS)
                return FlowRunResult.Failure(
                    kind = FlowFailureKind.CANCELLED,
                    message = "Flow run cancelled.",
                    errorCode = "cancelled",
                )
            }

            val stdoutFuture = CompletableFuture.supplyAsync {
                readBounded(process.inputStream, MAX_STDOUT_BYTES)
            }
            val stderrFuture = CompletableFuture.supplyAsync {
                readBounded(process.errorStream, MAX_STDERR_BYTES)
            }

            try {
                process.outputStream.use { out ->
                    out.write(payloadJson)
                    out.flush()
                }
            } catch (_: Exception) {
                // Process may have exited early or been cancelled; exit status below reports why.
            }

            val hardWaitMs = request.limits.timeoutMs + request.limits.javaGraceMarginMs
            val exited = process.waitFor(hardWaitMs, TimeUnit.MILLISECONDS)
            if (!exited) {
                FlowRunHandle.destroyTreeForcibly(process)
                process.waitFor(2, TimeUnit.SECONDS)
                val stderrText = runCatching { stderrFuture.get(500, TimeUnit.MILLISECONDS).toUtf8().trim() }.getOrNull()
                return if (cancelled.get()) {
                    FlowRunResult.Failure(
                        kind = FlowFailureKind.CANCELLED,
                        message = "Flow run cancelled.",
                        errorCode = "cancelled",
                        stderr = stderrText?.ifEmpty { null },
                    )
                } else {
                    FlowRunResult.Failure(
                        kind = FlowFailureKind.TIMEOUT,
                        message = "Script timed out after ${request.limits.timeoutMs} ms and was stopped.",
                        errorCode = "timeout",
                        stderr = stderrText?.ifEmpty { null },
                    )
                }
            }

            val exitCode = process.exitValue()
            val stdoutBytes = runCatching { stdoutFuture.get(2, TimeUnit.SECONDS) }.getOrElse { ByteArray(0) }
            val stderrText = runCatching { stderrFuture.get(2, TimeUnit.SECONDS).toUtf8().trim() }.getOrElse { "" }

            if (cancelled.get()) {
                return FlowRunResult.Failure(
                    kind = FlowFailureKind.CANCELLED,
                    message = "Flow run cancelled.",
                    errorCode = "cancelled",
                    exitCode = exitCode,
                    stderr = stderrText.ifEmpty { null },
                )
            }

            if (exitCode != 0) {
                val isHardMemory = exitCode == MEMORY_LIMIT_EXIT_CODE ||
                    exitCode == -1073741801 || // Windows STATUS_NO_MEMORY (0xC0000017)
                    stderrText.contains("OSC_HARD_MEMORY_LIMIT") ||
                    stderrText.contains("memory allocation of", ignoreCase = true)
                if (isHardMemory) {
                    return FlowRunResult.Failure(
                        kind = FlowFailureKind.MEMORY_LIMIT,
                        message = "Script exceeded the memory limit (${request.limits.maxMemoryMb} MB) and was stopped.",
                        errorCode = "memory_limit",
                        exitCode = exitCode,
                        stderr = stderrText.ifEmpty { null },
                    )
                }
                if (exitCode == SIGXCPU_EXIT_CODE) {
                    return FlowRunResult.Failure(
                        kind = FlowFailureKind.TIMEOUT,
                        message = "Script exceeded its processor time limit (${request.limits.timeoutMs} ms) and was stopped.",
                        errorCode = "timeout",
                        exitCode = exitCode,
                        stderr = stderrText.ifEmpty { null },
                    )
                }
                return FlowRunResult.Failure(
                    kind = FlowFailureKind.CRASHED,
                    message = stderrText.ifEmpty { "Script runner stopped unexpectedly (exit $exitCode)." },
                    exitCode = exitCode,
                    stderr = stderrText.ifEmpty { null },
                )
            }

            return parseStdout(stdoutBytes.toUtf8(), tempDir, request)
        } catch (e: Exception) {
            return if (cancelled.get()) {
                FlowRunResult.Failure(
                    kind = FlowFailureKind.CANCELLED,
                    message = "Flow run cancelled.",
                    errorCode = "cancelled",
                )
            } else {
                FlowRunResult.Failure(
                    kind = FlowFailureKind.IO_ERROR,
                    message = "Failed to execute flow-runner: ${e.message ?: e.javaClass.simpleName}",
                )
            }
        } finally {
            processRef.getAndSet(null)?.let { proc ->
                if (proc.isAlive) {
                    FlowRunHandle.destroyTreeForcibly(proc)
                    runCatching { proc.waitFor(1, TimeUnit.SECONDS) }
                }
            }
            deleteRecursively(tempDir)
        }
    }

    private fun buildRequestJson(documentElement: JsonElement, request: FlowRunRequest): JsonObject =
        JsonObject().apply {
            add("document", documentElement)
            add("inputs", request.inputs)
            addProperty("timeout_ms", request.limits.timeoutMs)
            addProperty("max_memory_mb", request.limits.maxMemoryMb)
            addProperty("max_blocks", request.limits.maxBlocks)
            addProperty("max_threads", request.limits.maxThreads)
            addProperty("trace", request.trace)
            addProperty("schematic_format", request.schematicFormat.wire)
            request.dataVersion?.let { addProperty("data_version", it) }
        }

    private fun parseStdout(stdout: String, tempDir: Path, request: FlowRunRequest): FlowRunResult {
        val line = stdout.lineSequence().lastOrNull { it.isNotBlank() }?.trim()
            ?: return FlowRunResult.Failure(
                kind = FlowFailureKind.CRASHED,
                message = "flow-runner exited 0 without producing JSON output.",
                exitCode = 0,
            )

        val root = try {
            JsonParser.parseString(line).asJsonObject
        } catch (e: Exception) {
            return FlowRunResult.Failure(
                kind = FlowFailureKind.CRASHED,
                message = "Malformed JSON from flow-runner: ${e.message}",
                exitCode = 0,
            )
        }

        val ok = root.get("ok")?.takeIf { !it.isJsonNull }?.asBoolean == true
        if (!ok) {
            val error = root.string("error") ?: "Flow execution failed."
            val errorCode = root.string("error_code")
            val nodeId = root.string("node_id")
            val issues = parseValidationIssues(root.get("validation_issues"))
            return FlowRunResult.Failure(
                kind = FlowFailureKind.fromErrorCode(errorCode),
                message = error,
                errorCode = errorCode,
                nodeId = nodeId,
                validationIssues = issues,
                exitCode = 0,
            )
        }

        val canonicalTempDir = tempDir.toRealPath()
        val outputs = ArrayList<FlowOutputEntry>()
        val outputsArr = root.getAsJsonArray("outputs") ?: JsonArray()
        for (el in outputsArr) {
            val obj = el.asJsonObject
            val name = obj.string("name") ?: ""
            val kind = obj.string("kind") ?: "value"
            val file = obj.string("file")
            val format = obj.string("format")
            val bytesDeclared = obj.int("bytes")
            val summary = obj.get("summary")?.takeIf { !it.isJsonNull }
            val value = obj.get("value")?.takeIf { !it.isJsonNull }

            val data = if (file != null) {
                val resolved = canonicalTempDir.resolve(file).normalize()
                if (!resolved.startsWith(canonicalTempDir) || !Files.isRegularFile(resolved)) {
                    return FlowRunResult.Failure(
                        kind = FlowFailureKind.IO_ERROR,
                        message = "Output file '$file' is missing or escapes the run directory.",
                        exitCode = 0,
                    )
                }
                val size = Files.size(resolved)
                if (size > request.limits.maxOutputBytes) {
                    return FlowRunResult.Failure(
                        kind = FlowFailureKind.OUTPUT_TOO_LARGE,
                        message = "Output file '$file' ($size bytes) exceeds maxOutputBytes (${request.limits.maxOutputBytes}).",
                        errorCode = "output_too_large",
                        exitCode = 0,
                    )
                }
                Files.readAllBytes(resolved)
            } else {
                null
            }

            outputs += FlowOutputEntry(
                name = name,
                kind = kind,
                file = file,
                format = format,
                bytes = bytesDeclared ?: data?.size,
                data = data,
                summary = summary,
                value = value,
            )
        }

        val stats = root.get("stats")?.takeIf { it.isJsonObject }?.asJsonObject?.let { s ->
            FlowRunStats(
                totalMs = s.double("total_ms") ?: s.double("elapsed_ms") ?: 0.0,
                compileMs = s.double("compile_ms") ?: 0.0,
                runMs = s.double("run_ms") ?: 0.0,
                nodesExecuted = s.int("nodes_executed") ?: 0,
                nodesNative = s.int("nodes_native") ?: 0,
                nodesCached = s.int("nodes_cached") ?: 0,
                hostBytesUsed = s.long("host_bytes_used") ?: 0L,
                waveCount = s.int("wave_count") ?: 0,
            )
        }

        val runtime = root.get("runtime")?.takeIf { it.isJsonObject }?.asJsonObject?.let { r ->
            FlowRuntimeInfo(
                workerThreads = r.int("worker_threads") ?: 0,
                peakRustHeapBytes = r.long("peak_rust_heap_bytes") ?: 0L,
                osEnforcement = r.string("os_enforcement") ?: "",
            )
        }

        val logs = (root.get("logs")?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()).mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val o = el.asJsonObject
            FlowLogEntry(
                nodeId = o.string("node_id") ?: o.string("nodeId"),
                level = o.string("level") ?: "info",
                message = o.string("message") ?: "",
            )
        }

        val issues = parseValidationIssues(root.get("validation_issues"))
        val trace = parseTrace(root.get("trace"))

        return FlowRunResult.Success(
            outputs = outputs,
            stats = stats,
            logs = logs,
            validationIssues = issues,
            trace = trace,
            runtime = runtime,
            rawJson = root,
        )
    }

    private fun parseInputField(o: JsonObject): FlowInputField? {
        val name = o.string("name")?.takeIf { it.isNotBlank() } ?: return null
        val typeObj = o.get("type")?.takeIf { it.isJsonObject }?.asJsonObject
        val kind = typeObj?.string("kind") ?: "any"
        val options = (typeObj?.get("options")?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray())
            .mapNotNull { el -> el.takeIf { it.isJsonPrimitive }?.asString }
        val optionLabels = LinkedHashMap<String, String>()
        typeObj?.get("labels")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.forEach { (k, v) ->
            if (v.isJsonPrimitive) optionLabels[k] = v.asString
        }
        val defaultVal = o.get("default")?.takeIf { !it.isJsonNull }
            ?: typeObj?.get("default")?.takeIf { !it.isJsonNull }
        return FlowInputField(
            name = name,
            label = o.string("label")?.takeIf { it.isNotBlank() } ?: name.replace('_', ' ').replaceFirstChar { it.uppercase() },
            kind = kind,
            widget = typeObj?.string("widget"),
            description = o.string("description"),
            defaultValue = defaultVal,
            min = typeObj?.double("min"),
            max = typeObj?.double("max"),
            step = typeObj?.double("step"),
            integer = typeObj?.bool("integer") ?: false,
            options = options,
            optionLabels = optionLabels,
            required = o.bool("required") ?: false,
        )
    }

    private fun parseValidationIssues(element: JsonElement?): List<FlowValidationIssue> {
        if (element == null || !element.isJsonArray) return emptyList()
        return element.asJsonArray.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val o = el.asJsonObject
            FlowValidationIssue(
                field = o.string("field"),
                severity = o.string("severity") ?: "error",
                message = o.string("message") ?: "",
            )
        }
    }

    private fun parseTrace(element: JsonElement?): List<FlowNodeTrace>? {
        if (element == null || element.isJsonNull) return null
        val entries = ArrayList<FlowNodeTrace>()
        when {
            element.isJsonArray -> {
                for (el in element.asJsonArray) {
                    if (el.isJsonObject) entries += parseTraceEntry(null, el.asJsonObject)
                }
            }
            element.isJsonObject -> {
                for ((key, value) in element.asJsonObject.entrySet()) {
                    if (value.isJsonObject) entries += parseTraceEntry(key, value.asJsonObject)
                }
            }
            else -> return null
        }
        return entries
    }

    private fun parseTraceEntry(fallbackId: String?, o: JsonObject): FlowNodeTrace =
        FlowNodeTrace(
            nodeId = o.string("node_id") ?: fallbackId ?: "",
            nodeType = o.string("node_type") ?: "",
            label = o.string("label") ?: "",
            status = o.string("status") ?: "",
            ms = o.double("ms") ?: 0.0,
            cached = o.bool("cached") ?: false,
            nativeFastPath = o.bool("native_fast_path") ?: false,
            value = o.get("value")?.takeIf { !it.isJsonNull },
            error = o.string("error"),
        )

    private fun readBounded(stream: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        stream.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                val remaining = maxBytes - out.size()
                if (remaining > 0) {
                    out.write(buf, 0, minOf(n, remaining))
                }
            }
        }
        return out.toByteArray()
    }

    private fun deleteRecursively(root: Path) {
        runCatching {
            if (!Files.exists(root)) return
            Files.walk(root).use { walk ->
                walk.sorted(Comparator.reverseOrder()).forEach { path ->
                    runCatching { Files.deleteIfExists(path) }
                }
            }
        }
    }

    private fun ByteArray.toUtf8(): String = String(this, StandardCharsets.UTF_8)

    private fun JsonObject.string(key: String): String? =
        get(key)?.takeIf { !it.isJsonNull }?.asString

    private fun JsonObject.int(key: String): Int? =
        get(key)?.takeIf { !it.isJsonNull }?.asInt

    private fun JsonObject.long(key: String): Long? =
        get(key)?.takeIf { !it.isJsonNull }?.asLong

    private fun JsonObject.double(key: String): Double? =
        get(key)?.takeIf { !it.isJsonNull }?.asDouble

    private fun JsonObject.bool(key: String): Boolean? =
        get(key)?.takeIf { !it.isJsonNull }?.asBoolean
}
