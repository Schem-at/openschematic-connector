package org.openschematic.connector.core.flow

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates local `flow-runner` runs with monotonic run IDs, per-start SHA-256 verification
 * (when backed by [BundledFlowRunner]), and optional auto-cancellation of superseded runs.
 */
class FlowExecutorService(
    private val availabilityProvider: () -> BundledFlowRunner.Availability,
    private val verifier: ((Path, String?, Boolean) -> String?)? = null,
) {
    constructor(bundledRunner: BundledFlowRunner) : this(
        availabilityProvider = { bundledRunner.currentAvailability() },
        verifier = { path, sha, bundled -> bundledRunner.verifyBeforeStart(path, sha, bundled) },
    )

    constructor(runnerProvider: () -> Path?) : this(
        availabilityProvider = {
            val p = runnerProvider()
            if (p != null && FlowRunnerLocator.isUsableExecutable(p)) {
                BundledFlowRunner.Availability.Ready(
                    executable = p,
                    expectedSha256 = null,
                    bundled = false,
                    versionInfo = FlowRunnerVersionInfo("0.2.0", "69b366f", "local", "local"),
                )
            } else {
                BundledFlowRunner.Availability.Unavailable(
                    kind = FlowFailureKind.RUNNER_NOT_FOUND,
                    consoleMessage = "Local flow-runner binary is not installed for platform ${FlowRunnerLocator.currentPlatformKey()}.",
                    playerMessage = "Local flow-runner binary is not installed for platform ${FlowRunnerLocator.currentPlatformKey()}.",
                )
            }
        },
        verifier = null,
    )

    private val nextRunId = AtomicLong(0L)
    private val activeHandle = AtomicReference<FlowRunHandle?>(null)
    private val closed = AtomicBoolean(false)

    fun availability(): BundledFlowRunner.Availability = availabilityProvider()

    fun isAvailable(): Boolean = availability() is BundledFlowRunner.Availability.Ready

    fun processOrNull(): FlowRunnerProcess? {
        val ready = availability() as? BundledFlowRunner.Availability.Ready ?: return null
        return FlowRunnerProcess(
            executablePath = ready.executable,
            preStartVerifier = verifier?.let { v -> { path -> v(path, ready.expectedSha256, ready.bundled) } },
        )
    }

    fun submit(request: FlowRunRequest, cancelPrevious: Boolean = true): FlowRunHandle {
        val runId = nextRunId.incrementAndGet()
        if (closed.get()) {
            return completedHandle(
                runId,
                FlowRunResult.Failure(FlowFailureKind.CANCELLED, "Flow executor service is shut down."),
            )
        }

        val avail = availability()
        if (avail !is BundledFlowRunner.Availability.Ready) {
            val unavail = avail as BundledFlowRunner.Availability.Unavailable
            return completedHandle(
                runId,
                FlowRunResult.Failure(unavail.kind, unavail.playerMessage),
            )
        }

        if (cancelPrevious) {
            activeHandle.getAndSet(null)?.cancel()
        }

        val proc = FlowRunnerProcess(
            executablePath = avail.executable,
            preStartVerifier = verifier?.let { v -> { path -> v(path, avail.expectedSha256, avail.bundled) } },
        )
        val handle = proc.start(request, runId)
        activeHandle.set(handle)
        handle.future.whenComplete { _, _ ->
            activeHandle.compareAndSet(handle, null)
        }
        return handle
    }

    fun cancelActive(): Boolean = activeHandle.getAndSet(null)?.cancel() == true

    fun shutdown() {
        closed.set(true)
        cancelActive()
    }

    private fun completedHandle(runId: Long, result: FlowRunResult): FlowRunHandle =
        FlowRunHandle(
            runId = runId,
            future = CompletableFuture.completedFuture(result),
            cancelled = AtomicBoolean(false),
            processRef = AtomicReference(null),
        )
}
