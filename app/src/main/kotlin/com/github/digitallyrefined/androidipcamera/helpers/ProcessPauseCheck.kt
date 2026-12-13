package com.github.digitallyrefined.androidipcamera.helpers

import java.util.Locale

/** Both Android clocks read at one moment: elapsedRealtime counts deep sleep, uptimeMillis does not. */
internal data class ClockReading(val elapsedRealtimeMs: Long, val uptimeMs: Long)

/** A tick that ran late: [deepSleepMs] of the gap the device was suspended; [awakeStallMs] it was awake but this process did not run. */
internal data class ProcessPause(val gapMs: Long, val deepSleepMs: Long, val awakeStallMs: Long) {
    val isAwakeStall: Boolean get() = awakeStallMs >= ProcessPauseCheck.AWAKE_STALL_REPORT_MS
}

/**
 * Tells a frozen or starved process apart from a sleeping device, from two clock readings taken one
 * tick apart.
 *
 * The tick waits on a monotonic clock that stops in suspend, so it fires after [TICK_INTERVAL_MS] of
 * awake time and never wakes the device. Deep sleep then shows up as an elapsedRealtime gap with an
 * uptime gap of about one tick; a cgroup freeze or CPU starvation while awake makes both clocks run
 * past the tick. A gap with both reports both.
 */
internal object ProcessPauseCheck {
    const val TICK_INTERVAL_MS = 5_000L
    /** Beyond GC and scheduling jitter (well under 1 s), below VLC's 5 s OPTIONS+DESCRIBE budget (see RtspServer). */
    const val AWAKE_STALL_REPORT_MS = 2_000L
    /** Shorter suspends are routine with no viewer and would flood the log. */
    const val DEEP_SLEEP_REPORT_MS = 60_000L
    /** A stall line mentions sleep in the same gap from this length on. */
    const val MIN_SLEEP_IN_STALL_LINE_MS = 1_000L

    /** The pause between two ticks worth logging, or null when the tick ran on time or the clocks went backwards. */
    fun reportablePause(previousReading: ClockReading, currentReading: ClockReading, tickIntervalMs: Long = TICK_INTERVAL_MS): ProcessPause? {
        val gapMs = currentReading.elapsedRealtimeMs - previousReading.elapsedRealtimeMs
        val uptimeGapMs = currentReading.uptimeMs - previousReading.uptimeMs
        if (gapMs < 0 || uptimeGapMs < 0) return null
        val pause = ProcessPause(
            gapMs = gapMs,
            deepSleepMs = (gapMs - uptimeGapMs).coerceAtLeast(0),
            awakeStallMs = (uptimeGapMs - tickIntervalMs).coerceAtLeast(0),
        )
        return pause.takeIf { it.isAwakeStall || it.deepSleepMs >= DEEP_SLEEP_REPORT_MS }
    }

    /** The log line for [pause]. [lastRunAtText] is the wall time of the previous tick, e.g. "14:02:01". */
    fun logLine(pause: ProcessPause, lastRunAtText: String): String {
        if (!pause.isAwakeStall) {
            return "Device was in deep sleep for ${durationText(pause.deepSleepMs)}; last ran at $lastRunAtText"
        }
        val stallText = "Process did not run for ${durationText(pause.awakeStallMs)} while the device was awake " +
            "(frozen or starved by the system); last ran at $lastRunAtText"
        return if (pause.deepSleepMs >= MIN_SLEEP_IN_STALL_LINE_MS) {
            "$stallText; the device also slept ${durationText(pause.deepSleepMs)}"
        } else {
            stallText
        }
    }

    /** "850 ms", "4.2 s", "3 min 12 s", "4 min 05 s", "1 h 05 min". */
    fun durationText(durationMs: Long): String = when {
        durationMs < 1_000 -> "$durationMs ms"
        durationMs < 60_000 -> String.format(Locale.US, "%.1f s", durationMs / 1000.0)
        durationMs < 3_600_000 -> String.format(Locale.US, "%d min %02d s", durationMs / 60_000, (durationMs / 1000) % 60)
        else -> String.format(Locale.US, "%d h %02d min", durationMs / 3_600_000, (durationMs / 60_000) % 60)
    }
}
