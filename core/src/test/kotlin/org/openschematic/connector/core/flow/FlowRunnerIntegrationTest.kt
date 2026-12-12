package org.openschematic.connector.core.flow

import com.google.gson.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

class FlowRunnerIntegrationTest {

    private fun locateBuiltRunner(): Path? {
        FlowRunnerLocator.locate()?.let { return it }
        val bin = FlowRunnerLocator.executableName()
        val cwd = Paths.get("").toAbsolutePath().normalize()
        val candidates = listOf(
            cwd.resolve("native/flow-runner/target/release/$bin"),
            cwd.resolve("../native/flow-runner/target/release/$bin"),
        )
        return candidates.firstOrNull { FlowRunnerLocator.isUsableExecutable(it) }?.normalize()
    }

    /**
     * Reference Format 3 flow from FlowNodes (shape-sphere + field-voxelize) producing a 3D sphere schematic.
     */
    private val sphereFlowJson = """
        {
          "format": 3,
          "name": "Reference Sphere",
          "nodes": [
            {
              "id": "r",
              "type": "input",
              "data": { "field": { "name": "radius", "type": { "kind": "number", "default": 6 } } }
            },
            {
              "id": "s",
              "type": "code",
              "data": {
                "presetId": "shape-sphere",
                "code": "type Inputs = { radius: number };\ntype Outputs = { field: Field };\nfunction generate(inputs: Inputs): Outputs {\n  return { field: Field.sphere(Math.max(1, inputs.radius)) };\n}"
              }
            },
            {
              "id": "v",
              "type": "code",
              "data": {
                "presetId": "field-voxelize",
                "code": "type Inputs = { field: Field; material: Material; block: string };\ntype Outputs = { schematic: Build; blocks: number };\nfunction generate(inputs: Inputs): Outputs {\n  const mat = inputs.material || Material.solid(inputs.block || 'minecraft:stone_bricks');\n  const schematic = inputs.field.voxelize(mat, { name: 'Shape' });\n  return { schematic, blocks: schematic.blockCount() };\n}"
              }
            },
            { "id": "out", "type": "output", "data": { "label": "schematic" } }
          ],
          "edges": [
            { "source": "r", "target": "s", "targetHandle": "radius" },
            { "source": "s", "target": "v", "sourceHandle": "field", "targetHandle": "field" },
            { "source": "v", "target": "out", "sourceHandle": "schematic" }
          ]
        }
    """.trimIndent()

    /**
     * Multi-step repeat loop that runs for several seconds unless cut by flow-engine v0.2.0's
     * whole-run `timeout_ms` deadline or external cancellation.
     */
    private val slowRepeatFlowJson = """
        {
          "format": 3,
          "name": "Slow Repeat Loop",
          "nodes": [
            { "id": "init", "type": "constant", "data": { "value": 0 } },
            { "id": "iters", "type": "constant", "data": { "value": 4000 } },
            {
              "id": "rep",
              "type": "repeat",
              "data": {
                "subgraph": {
                  "format": 3,
                  "nodes": [
                    { "id": "st", "type": "input", "data": { "name": "state" } },
                    {
                      "id": "step",
                      "type": "code",
                      "data": {
                        "code": "function generate(inputs) { let s = inputs.state; for (let i = 0; i < 40000; i++) { s = (s + i) % 997; } return { state: s }; }"
                      }
                    },
                    { "id": "so", "type": "output", "data": { "label": "state" } }
                  ],
                  "edges": [
                    { "source": "st", "target": "step", "targetHandle": "state" },
                    { "source": "step", "target": "so", "sourceHandle": "state" }
                  ]
                }
              }
            },
            { "id": "out", "type": "output", "data": { "label": "final" } }
          ],
          "edges": [
            { "source": "init", "target": "rep", "targetHandle": "initial" },
            { "source": "iters", "target": "rep", "targetHandle": "count" },
            { "source": "rep", "target": "out", "sourceHandle": "state" }
          ]
        }
    """.trimIndent()

    @Test
    fun `runs reference Format 3 flow into a real litematic with per-node trace values`() {
        val runner = locateBuiltRunner()
        assumeTrue(runner != null, "flow-runner binary not built; skipping subprocess integration test")

        val process = FlowRunnerProcess(runner!!)
        val inputs = JsonObject().apply { addProperty("radius", 6) }
        val result = process.runBlocking(
            FlowRunRequest(
                documentJson = sphereFlowJson,
                inputs = inputs,
                schematicFormat = FlowSchematicFormat.LITEMATIC,
                trace = true,
            ),
        )

        assertTrue(result is FlowRunResult.Success, "Expected Success, got $result")
        val success = result as FlowRunResult.Success
        val schematic = success.firstSchematic()
        assertNotNull(schematic, "Expected schematic output in ${success.outputs}")
        assertEquals("output-0.litematic", schematic!!.file)
        assertEquals("litematic", schematic.format)

        val bytes = schematic.data!!
        assertTrue(bytes.size > 64, "Expected non-trivial .litematic bytes, got ${bytes.size}")
        assertEquals(0x1F.toByte(), bytes[0], "Expected GZIP magic byte 0")
        assertEquals(0x8B.toByte(), bytes[1], "Expected GZIP magic byte 1")

        val nbtBytes = GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readAllBytes() }
        assertEquals(0x0A.toByte(), nbtBytes[0], "Expected NBT TAG_Compound root")
        val asciiView = String(nbtBytes, StandardCharsets.ISO_8859_1)
        assertTrue(asciiView.contains("Regions"), "Expected Litematica Regions compound in NBT")
        assertTrue(asciiView.contains("Metadata"), "Expected Litematica Metadata compound in NBT")
        assertTrue(asciiView.contains("minecraft:stone_bricks"), "Expected stone_bricks in Litematica palette")
        assertEquals(2, success.stats?.nodesNative, "Expected both preset nodes to run on native fast-path")

        // Verify v0.2.0 trace entries carry value summaries
        val trace = success.trace
        assertNotNull(trace, "Expected trace entries when trace=true")
        assertTrue(trace!!.isNotEmpty(), "Expected non-empty trace")
        assertTrue(trace.any { it.value != null }, "Expected v0.2.0 trace entries to carry `value` summaries: $trace")
    }

    @Test
    fun `runs reference Format 3 flow as schem matching site default`() {
        val runner = locateBuiltRunner()
        assumeTrue(runner != null, "flow-runner binary not built")

        val process = FlowRunnerProcess(runner!!)
        val result = process.runBlocking(
            FlowRunRequest(
                documentJson = sphereFlowJson,
                schematicFormat = FlowSchematicFormat.SCHEM,
            ),
        )

        assertTrue(result is FlowRunResult.Success, "Expected Success, got $result")
        val schematic = (result as FlowRunResult.Success).firstSchematic()!!
        assertEquals("output-0.schem", schematic.file)
        assertEquals("schem", schematic.format)
        val bytes = schematic.data!!
        assertEquals(0x1F.toByte(), bytes[0])
        assertEquals(0x8B.toByte(), bytes[1])
    }

    @Test
    fun `enforces v0_2_0 whole-run deadline and returns typed timeout error_code`() {
        val runner = locateBuiltRunner()
        assumeTrue(runner != null, "flow-runner binary not built")

        val process = FlowRunnerProcess(runner!!)
        val startedAt = System.nanoTime()
        val result = process.runBlocking(
            FlowRunRequest(
                documentJson = slowRepeatFlowJson,
                limits = FlowRunLimits(
                    timeoutMs = 450L,
                    javaGraceMarginMs = 4_000L, // generous margin proves flow-engine itself cut the loop cleanly
                ),
            ),
        )
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

        assertTrue(result is FlowRunResult.Failure, "Expected Failure, got $result")
        val failure = result as FlowRunResult.Failure
        assertEquals(FlowFailureKind.TIMEOUT, failure.kind, "Expected TIMEOUT, got $failure")
        assertEquals("timeout", failure.errorCode, "Expected typed error_code 'timeout', got $failure")
        assertEquals(0, failure.exitCode, "Expected clean JSON failure exit 0 from flow-runner, got $failure")
        assertTrue(elapsedMs < 3_000L, "Whole-run deadline took too long: ${elapsedMs}ms")
    }

    @Test
    fun `refuses huge allocation with v0_2_0 typed memory_limit error_code and node_id`() {
        val runner = locateBuiltRunner()
        assumeTrue(runner != null, "flow-runner binary not built")

        val hugeBoxFlow = """
            {
              "format": 3,
              "nodes": [
                {
                  "id": "boom",
                  "type": "code",
                  "data": {
                    "code": "const b = Build.create('huge'); b.box(0, 0, 0, 999, 999, 799, 'minecraft:stone'); return { build: b };"
                  }
                },
                { "id": "out", "type": "output", "data": { "label": "build" } }
              ],
              "edges": [{ "source": "boom", "target": "out", "sourceHandle": "build" }]
            }
        """.trimIndent()

        val result = FlowRunnerProcess(runner!!).runBlocking(FlowRunRequest(documentJson = hugeBoxFlow))
        assertTrue(result is FlowRunResult.Failure, "Expected Failure for 800M-block box, got $result")
        val failure = result as FlowRunResult.Failure
        assertEquals(FlowFailureKind.MEMORY_LIMIT, failure.kind, "Expected MEMORY_LIMIT, got $failure")
        assertEquals("memory_limit", failure.errorCode, "Expected error_code 'memory_limit', got $failure")
        assertEquals("boom", failure.nodeId, "Expected failing node_id 'boom', got $failure")
        assertEquals(0, failure.exitCode)
    }

    @Test
    fun `reports typed cycle_detected error_code for cyclic graph`() {
        val runner = locateBuiltRunner()
        assumeTrue(runner != null, "flow-runner binary not built")

        val cyclicFlow = """
            {
              "format": 3,
              "nodes": [
                { "id": "a", "type": "code", "data": { "code": "return { x: 1 };" } },
                { "id": "b", "type": "code", "data": { "code": "return { x: 2 };" } }
              ],
              "edges": [
                { "source": "a", "target": "b" },
                { "source": "b", "target": "a" }
              ]
            }
        """.trimIndent()

        val result = FlowRunnerProcess(runner!!).runBlocking(FlowRunRequest(documentJson = cyclicFlow))
        assertTrue(result is FlowRunResult.Failure, "Expected Failure for cyclic graph, got $result")
        val failure = result as FlowRunResult.Failure
        assertEquals(FlowFailureKind.CYCLE_DETECTED, failure.kind, "Expected CYCLE_DETECTED, got $failure")
        assertEquals("cycle_detected", failure.errorCode, "Expected error_code 'cycle_detected', got $failure")
    }

    @Test
    fun `cancels active subprocess promptly and leaves no orphan process`() {
        val runner = locateBuiltRunner()
        assumeTrue(runner != null, "flow-runner binary not built")

        val process = FlowRunnerProcess(runner!!)
        val handle = process.start(
            FlowRunRequest(
                documentJson = slowRepeatFlowJson,
                limits = FlowRunLimits(timeoutMs = 15_000L),
            ),
            runId = 42L,
        )

        val waitPidDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        var pid: Long? = null
        while (pid == null && System.nanoTime() < waitPidDeadline) {
            pid = handle.pidOrNull()
            if (pid == null) Thread.sleep(15)
        }
        assertNotNull(pid, "Expected subprocess PID to become visible")
        Thread.sleep(150)

        val cancelStart = System.nanoTime()
        assertTrue(handle.cancel(), "Expected cancel() to return true on first call")
        val result = handle.future.get(3, TimeUnit.SECONDS)
        val cancelElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStart)

        assertTrue(result is FlowRunResult.Failure, "Expected Failure on cancel, got $result")
        assertEquals(FlowFailureKind.CANCELLED, (result as FlowRunResult.Failure).kind)
        assertTrue(cancelElapsedMs < 1_500L, "Cancellation took too long: ${cancelElapsedMs}ms")

        val stillAlive = ProcessHandle.of(pid!!).map { it.isAlive }.orElse(false)
        assertFalse(stillAlive, "Cancelled flow-runner process (pid=$pid) is still alive")
    }

    @Test
    fun `FlowExecutorService cancels superseded run when new run is submitted`() {
        val runner = locateBuiltRunner()
        assumeTrue(runner != null, "flow-runner binary not built")

        val service = FlowExecutorService { runner }
        try {
            val first = service.submit(
                FlowRunRequest(
                    documentJson = slowRepeatFlowJson,
                    limits = FlowRunLimits(timeoutMs = 15_000L),
                ),
            )
            Thread.sleep(150)

            val second = service.submit(
                FlowRunRequest(
                    documentJson = sphereFlowJson,
                    schematicFormat = FlowSchematicFormat.LITEMATIC,
                ),
                cancelPrevious = true,
            )

            val firstResult = first.future.get(3, TimeUnit.SECONDS)
            val secondResult = second.future.get(10, TimeUnit.SECONDS)

            assertTrue(firstResult is FlowRunResult.Failure)
            assertEquals(FlowFailureKind.CANCELLED, (firstResult as FlowRunResult.Failure).kind)
            assertTrue(secondResult is FlowRunResult.Success, "Expected second run to succeed, got $secondResult")
            assertNotNull((secondResult as FlowRunResult.Success).firstSchematic())
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `FlowTrustStore persists consent per flowId and invalidates on document edit`(@TempDir tempDir: Path) {
        val trustPath = tempDir.resolve("flow-trust.json")
        val shaV1 = FlowTrustStore.sha256Hex(sphereFlowJson)
        val shaV2 = FlowTrustStore.sha256Hex(sphereFlowJson + " ")

        val store = FlowTrustStore(trustPath)
        assertFalse(store.isTrusted("flow_abc", shaV1))

        store.trust("flow_abc", shaV1)
        assertTrue(store.isTrusted("flow_abc", shaV1))
        assertFalse(store.isTrusted("flow_abc", shaV2), "Edited document must require fresh consent")

        val reloaded = FlowTrustStore(trustPath)
        assertTrue(reloaded.isTrusted("flow_abc", shaV1))
        assertTrue(reloaded.revoke("flow_abc"))
        assertFalse(reloaded.isTrusted("flow_abc", shaV1))
    }
}
