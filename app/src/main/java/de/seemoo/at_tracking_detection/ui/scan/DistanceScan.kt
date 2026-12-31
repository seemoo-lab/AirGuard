package de.seemoo.at_tracking_detection.ui.scan

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

private const val SCAN_DURATION_MS = 30_000L

/** Work owned by one registration of the distance screen's scan callback. */
internal class DistanceScan(private val scope: CoroutineScope, onTimeout: () -> Unit) {
    private var lookup: Job? = null
    private val timeout = scope.launch {
        delay(SCAN_DURATION_MS)
        onTimeout()
    }

    fun accept(timestampNanos: Long, nowNanos: Long, previousNanos: Long?): Boolean {
        // Registration replays the last ten readings, even if none are recent.
        if (nowNanos - timestampNanos !in 0L until TimeUnit.MILLISECONDS.toNanos(SCAN_DURATION_MS)) return false
        if (previousNanos != null && timestampNanos < previousNanos) return false
        timeout.cancel()
        return true
    }

    fun lookupIfIdle(block: suspend () -> Unit) {
        if (lookup?.isActive != true) lookup = scope.launch { block() }
    }

    fun cancel() {
        timeout.cancel()
        lookup?.cancel()
    }
}
