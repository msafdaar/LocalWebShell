package com.webshell.app

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Periodically snapshots the served folder's file metadata (size & lastModified).
 * Unlike OS FileObserver, snapshot comparison reliably detects atomic rename-saves
 * from mobile code editors, nested subdirectories, new files, and deletions across
 * Android 7 through Android 15 (and SAF folders).
 */
class FolderWatcher(
    private val providerSupplier: () -> ResourceProvider?,
    private val onChanged: () -> Unit,
    private val intervalMs: Long = 1500L
) {
    private var executor: ScheduledExecutorService? = null

    @Volatile
    private var lastSnapshot: Map<String, String>? = null

    @Synchronized
    fun start() {
        if (executor != null) return
        val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "WebShell-FolderWatcher").apply { isDaemon = true }
        }
        executor = scheduler
        scheduler.scheduleWithFixedDelay(
            { checkOnce() },
            0L,
            intervalMs,
            TimeUnit.MILLISECONDS
        )
    }

    @Synchronized
    fun resetBaseline() {
        lastSnapshot = null
    }

    @Synchronized
    fun stop() {
        executor?.shutdownNow()
        executor = null
    }

    private fun checkOnce() {
        val provider = providerSupplier() ?: return
        val current = provider.takeSnapshot() ?: return
        val previous = lastSnapshot
        lastSnapshot = current

        if (previous != null && previous != current) {
            onChanged()
        }
    }
}
