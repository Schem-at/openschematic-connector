package org.openschematic.connector.fabric

import com.google.gson.JsonObject
import net.minecraft.nbt.NbtAccounter
import net.minecraft.nbt.NbtIo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.openschematic.connector.core.flow.FlowFailureKind
import org.openschematic.connector.core.flow.FlowRunLimits
import org.openschematic.connector.core.flow.FlowRunRequest
import org.openschematic.connector.core.flow.FlowRunResult
import org.openschematic.connector.core.flow.FlowRunnerLocator
import org.openschematic.connector.core.flow.FlowRunnerProcess
import org.openschematic.connector.core.flow.FlowSchematicFormat
import java.io.ByteArrayInputStream
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/**
 * End-to-end verification in the Fabric module that `flow-runner` (FlowNodes v0.2.0) executes a
 * Format 3 flow into a `.litematic` readable by Minecraft's own `NbtIo`, and respects deadline + cancel.
 */
class FlowRunnerMinecraftTest {

    private fun locateBuiltRunner(): Path? {
        FlowRunnerLocator.locate()?.let { return it }
        val bin = FlowRunnerLocator.executableName()
        var cur: Path? = Paths.get("").toAbsolutePath().normalize()
        repeat(5) {
            val base = cur ?: return@repeat
            val candidate = base.resolve("native/flow-runner/target/release/$bin")
            if (FlowRunnerLocator.isUsableExecutable(candidate)) return candidate.normalize()
            cur = base.parent
        }
        return null
    }

    private val sphereFlowJson = """
        {
          "format": 3,
          "name": "Reference Sphere",
          "nodes": [
            {
              "id": "r",
              "type": "input",
              "data": { "field": { "name": "radius", "type": { "kind": "number", "default": 5 } } }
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

    @Test
    fun `generates a litematic valid under Minecraft NbtIo`() {
        val runner = locateBuiltRunner()
        assumeTrue(runner != null, "flow-runner binary not built")

        val result = FlowRunnerProcess(runner!!).runBlocking(
            FlowRunRequest(
                documentJson = sphereFlowJson,
                inputs = JsonObject().apply { addProperty("radius", 5) },
                schematicFormat = FlowSchematicFormat.LITEMATIC,
            ),
        )

        assertTrue(result is FlowRunResult.Success, "Expected Success, got $result")
        val schematic = (result as FlowRunResult.Success).firstSchematic()
        assertNotNull(schematic)
        assertEquals("output-0.litematic", schematic!!.file)

        val root = NbtIo.readCompressed(ByteArrayInputStream(schematic.data!!), NbtAccounter.unlimitedHeap())
        assertTrue(root.contains("Metadata"), "Litematic NBT missing Metadata tag")
        assertTrue(root.contains("Regions"), "Litematic NBT missing Regions tag")
        assertTrue(root.contains("Version"), "Litematic NBT missing Version tag")

        val metadata = root.getCompound("Metadata").orElseThrow()
        val totalBlocks = metadata.getInt("TotalBlocks").orElse(0)
        assertTrue(totalBlocks > 200, "Expected sphere with >200 blocks in Litematica Metadata, got $totalBlocks")
    }

    @Test
    fun `respects whole-run deadline and cancellation from Fabric module`() {
        val runner = locateBuiltRunner()
        assumeTrue(runner != null, "flow-runner binary not built")

        val spinFlow = """
            {
              "format": 3,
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
                        { "id": "step", "type": "code", "data": { "code": "function generate(inputs) { let s = inputs.state; for (let i = 0; i < 40000; i++) { s = (s + i) % 997; } return { state: s }; }" } },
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

        val proc = FlowRunnerProcess(runner!!)

        val timeoutResult = proc.runBlocking(
            FlowRunRequest(
                documentJson = spinFlow,
                limits = FlowRunLimits(timeoutMs = 400L, javaGraceMarginMs = 4_000L),
            ),
        )
        assertTrue(timeoutResult is FlowRunResult.Failure)
        val failure = timeoutResult as FlowRunResult.Failure
        assertEquals(FlowFailureKind.TIMEOUT, failure.kind)
        assertEquals("timeout", failure.errorCode)
        assertEquals(0, failure.exitCode)

        val handle = proc.start(
            FlowRunRequest(
                documentJson = spinFlow,
                limits = FlowRunLimits(timeoutMs = 15_000L),
            ),
            runId = 7L,
        )
        Thread.sleep(200)
        val pid = handle.pidOrNull()
        assertTrue(handle.cancel())
        val cancelResult = handle.future.get(3, TimeUnit.SECONDS)
        assertTrue(cancelResult is FlowRunResult.Failure)
        assertEquals(FlowFailureKind.CANCELLED, (cancelResult as FlowRunResult.Failure).kind)
        if (pid != null) {
            assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
        }
    }
}
