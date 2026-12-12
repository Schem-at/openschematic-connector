package org.openschematic.connector.core.flow

import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Hybrid live-reload watcher for local `.flow.json` and `.flow.ts` scripts.
 *
 * Uses JDK `WatchService` (instant on Linux `inotify` and Windows `ReadDirectoryChangesW`)
 * combined with a 200 ms `mtime + size` poller on the currently active script file so macOS
 * reloads in ~200 ms instead of OpenJDK's 2,000 ms `PollingWatchService` delay.
 * Debounces bursts (150 ms) to ignore editor write-temp-and-rename patterns cleanly.
 */
class ScriptFileWatcher(
    private val rootDir: Path,
    private val debounceMs: Long = 150L,
    private val pollIntervalMs: Long = 200L,
    private val onScriptChanged: (Path) -> Unit,
    private val onDirectoryChanged: () -> Unit = {},
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val activeFile = AtomicReference<Path?>(null)
    @Volatile private var activeFingerprint: Pair<Long, Long>? = null
    @Volatile private var watchService: WatchService? = null
    @Volatile private var thread: Thread? = null

    fun watchActiveFile(path: Path?) {
        val norm = path?.toAbsolutePath()?.normalize()
        activeFile.set(norm)
        activeFingerprint = norm?.let(::fingerprint)
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Files.createDirectories(rootDir)
        val ws = runCatching {
            FileSystems.getDefault().newWatchService().also { service ->
                rootDir.register(
                    service,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE,
                )
            }
        }.getOrNull()
        watchService = ws

        val worker = Thread({ loop(ws) }, "osc-script-watcher").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
        thread = worker
        worker.start()
    }

    private fun loop(ws: WatchService?) {
        var pendingActiveAt = 0L
        var pendingDirAt = 0L

        while (running.get()) {
            try {
                // 1. Poll WatchService up to pollIntervalMs
                val key = ws?.poll(pollIntervalMs, TimeUnit.MILLISECONDS)
                if (key != null) {
                    var touchedActive = false
                    var touchedDir = false
                    val currentActive = activeFile.get()
                    for (event in key.pollEvents()) {
                        val rel = event.context() as? Path ?: continue
                        val full = rootDir.resolve(rel).toAbsolutePath().normalize()
                        if (rel.toString().startsWith(".")) continue
                        if (FlowDocumentFormat.isScriptFile(full)) {
                            touchedDir = true
                            if (currentActive != null && full == currentActive) {
                                touchedActive = true
                            }
                        }
                    }
                    key.reset()
                    val now = System.currentTimeMillis()
                    if (touchedDir) pendingDirAt = now
                    if (touchedActive) {
                        activeFingerprint = activeFile.get()?.let(::fingerprint)
                        pendingActiveAt = now
                    }
                } else if (ws == null) {
                    Thread.sleep(pollIntervalMs)
                }

                // 2. Fast active-file mtime+size check (essential on macOS where WatchService polls every 2s)
                val currentActive = activeFile.get()
                if (currentActive != null && Files.isRegularFile(currentActive)) {
                    val fp = fingerprint(currentActive)
                    if (fp != null && fp != activeFingerprint) {
                        activeFingerprint = fp
                        pendingActiveAt = System.currentTimeMillis()
                    }
                }

                // 3. Fire debounced callbacks
                val now = System.currentTimeMillis()
                if (pendingDirAt > 0L && now - pendingDirAt >= debounceMs) {
                    pendingDirAt = 0L
                    runCatching { onDirectoryChanged() }
                }
                if (pendingActiveAt > 0L && now - pendingActiveAt >= debounceMs) {
                    pendingActiveAt = 0L
                    val target = activeFile.get()
                    if (target != null && Files.isRegularFile(target)) {
                        runCatching { onScriptChanged(target) }
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (_: Exception) {
                // Keep watcher resilient to transient editor lock/rename errors.
            }
        }
    }

    private fun fingerprint(path: Path): Pair<Long, Long>? = runCatching {
        if (!Files.isRegularFile(path)) return null
        Files.getLastModifiedTime(path).toMillis() to Files.size(path)
    }.getOrNull()

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { watchService?.close() }
        thread?.interrupt()
    }
}
