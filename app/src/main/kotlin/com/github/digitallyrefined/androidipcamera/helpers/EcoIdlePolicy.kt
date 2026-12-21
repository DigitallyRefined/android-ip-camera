package com.github.digitallyrefined.androidipcamera.helpers

/**
 * Pure decisions for eco frame rate. Drops the pipeline to a low frame rate when doing so cuts
 * heat and power without hurting a live view:
 *  - while continuous/scheduled recording runs with no live viewer connected, even on a charger
 *    or when the device is already warm, because 24/7 encoding is the workload that overheats;
 *  - while idle (unplugged, no consumers and thermal normal).
 * A connected viewer, manual/motion recording, snapshot or preview restores the full rate.
 */
object EcoIdlePolicy {
    const val EVALUATION_INTERVAL_MS = 5_000L
    const val RESTORE_COOLDOWN_MS = 30_000L
    const val IDLE_STABLE_MS = 15_000L
    const val ECO_FPS = 5
    const val MIN_FPS = 1

    sealed interface Verdict {
        data object Drop : Verdict
        data object Restore : Verdict
        data object Hold : Verdict
    }

    data class State(
        val active: Boolean = false,
        val idleSinceMs: Long? = null,
        val restoreNotBeforeMs: Long = 0L,
    )

    data class Decision(val verdict: Verdict, val nextState: State)

    fun floorFps(userFps: Int, ecoFps: Int = ECO_FPS, minFps: Int = MIN_FPS): Int =
        ecoFps.coerceIn(minFps, maxOf(minFps, userFps))

    fun evaluate(
        enabled: Boolean,
        charging: Boolean,
        hasConsumers: Boolean,
        thermalNormal: Boolean,
        nowMs: Long,
        state: State,
        recordingActive: Boolean = false,
    ): Decision {
        val recordingEco = enabled && recordingActive && !hasConsumers
        val idle = enabled && !charging && !hasConsumers && thermalNormal
        if (!recordingEco && !idle) {
            return if (state.active) {
                Decision(
                    Verdict.Restore,
                    State(active = false, idleSinceMs = null, restoreNotBeforeMs = nowMs + RESTORE_COOLDOWN_MS),
                )
            } else {
                Decision(
                    Verdict.Hold,
                    State(active = false, idleSinceMs = null, restoreNotBeforeMs = state.restoreNotBeforeMs),
                )
            }
        }
        if (state.active) return Decision(Verdict.Hold, state)
        val idleSince = state.idleSinceMs ?: nowMs
        val stable = nowMs - idleSince >= IDLE_STABLE_MS
        val cooled = nowMs >= state.restoreNotBeforeMs
        return if (stable && cooled) {
            Decision(
                Verdict.Drop,
                State(active = true, idleSinceMs = idleSince, restoreNotBeforeMs = state.restoreNotBeforeMs),
            )
        } else {
            Decision(
                Verdict.Hold,
                State(active = false, idleSinceMs = idleSince, restoreNotBeforeMs = state.restoreNotBeforeMs),
            )
        }
    }
}

/** Cross-thread eco state read by frame paths. */
object EcoIdleState {
    @Volatile var active: Boolean = false
    @Volatile var effectiveFps: Int = 0

    fun applyFps(userFps: Int) {
        val fps = if (active) EcoIdlePolicy.floorFps(userFps) else userFps
        effectiveFps = fps
    }
}
