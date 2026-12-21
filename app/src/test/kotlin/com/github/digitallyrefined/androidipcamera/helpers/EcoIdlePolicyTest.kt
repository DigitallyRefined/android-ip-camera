package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EcoIdlePolicyTest {

    @Test
    fun `floor never raises the user rate`() {
        assertEquals(5, EcoIdlePolicy.floorFps(30))
        assertEquals(3, EcoIdlePolicy.floorFps(3))
        assertEquals(1, EcoIdlePolicy.floorFps(1))
    }

    @Test
    fun `idle holds stable before dropping`() {
        var state = EcoIdlePolicy.State()
        var decision = EcoIdlePolicy.evaluate(true, false, false, true, 1_000, state)
        assertEquals(EcoIdlePolicy.Verdict.Hold, decision.verdict)
        state = decision.nextState
        decision = EcoIdlePolicy.evaluate(true, false, false, true, 10_000, state)
        assertEquals(EcoIdlePolicy.Verdict.Hold, decision.verdict)
        state = decision.nextState
        decision = EcoIdlePolicy.evaluate(true, false, false, true, 20_000, state)
        assertEquals(EcoIdlePolicy.Verdict.Drop, decision.verdict)
        assertTrue(decision.nextState.active)
    }

    @Test
    fun `a consumer restores immediately and starts the cooldown`() {
        val active = EcoIdlePolicy.State(active = true, idleSinceMs = 0, restoreNotBeforeMs = 0)
        val decision = EcoIdlePolicy.evaluate(true, false, true, true, 50_000, active)
        assertEquals(EcoIdlePolicy.Verdict.Restore, decision.verdict)
        assertTrue(!decision.nextState.active)
        assertEquals(80_000, decision.nextState.restoreNotBeforeMs)
    }

    @Test
    fun `charging or thermal escalation never drops when idle`() {
        val state = EcoIdlePolicy.State()
        assertEquals(
            EcoIdlePolicy.Verdict.Hold,
            EcoIdlePolicy.evaluate(true, true, false, true, 100_000, state).verdict,
        )
        assertEquals(
            EcoIdlePolicy.Verdict.Hold,
            EcoIdlePolicy.evaluate(true, false, false, false, 100_000, state).verdict,
        )
        assertEquals(
            EcoIdlePolicy.Verdict.Hold,
            EcoIdlePolicy.evaluate(false, false, false, true, 100_000, state).verdict,
        )
    }

    @Test
    fun `continuous recording drops even while charging or thermally elevated`() {
        val state = EcoIdlePolicy.State(idleSinceMs = 0)
        val charging = EcoIdlePolicy.evaluate(
            enabled = true,
            charging = true,
            hasConsumers = false,
            thermalNormal = true,
            nowMs = 20_000,
            state = state,
            recordingActive = true,
        )
        assertEquals(EcoIdlePolicy.Verdict.Drop, charging.verdict)
        assertTrue(charging.nextState.active)

        val warm = EcoIdlePolicy.evaluate(
            enabled = true,
            charging = false,
            hasConsumers = false,
            thermalNormal = false,
            nowMs = 20_000,
            state = state,
            recordingActive = true,
        )
        assertEquals(EcoIdlePolicy.Verdict.Drop, warm.verdict)
        assertTrue(warm.nextState.active)
    }

    @Test
    fun `continuous recording keeps full rate when disabled or a viewer is connected`() {
        val state = EcoIdlePolicy.State(idleSinceMs = 0)
        assertEquals(
            EcoIdlePolicy.Verdict.Hold,
            EcoIdlePolicy.evaluate(
                enabled = false,
                charging = true,
                hasConsumers = false,
                thermalNormal = false,
                nowMs = 20_000,
                state = state,
                recordingActive = true,
            ).verdict,
        )
        assertEquals(
            EcoIdlePolicy.Verdict.Hold,
            EcoIdlePolicy.evaluate(
                enabled = true,
                charging = true,
                hasConsumers = true,
                thermalNormal = false,
                nowMs = 20_000,
                state = state,
                recordingActive = true,
            ).verdict,
        )
    }

    @Test
    fun `a viewer restores an active continuous recording eco state`() {
        val active = EcoIdlePolicy.State(active = true, idleSinceMs = 0, restoreNotBeforeMs = 0)
        val decision = EcoIdlePolicy.evaluate(
            enabled = true,
            charging = true,
            hasConsumers = true,
            thermalNormal = false,
            nowMs = 50_000,
            state = active,
            recordingActive = true,
        )
        assertEquals(EcoIdlePolicy.Verdict.Restore, decision.verdict)
        assertTrue(!decision.nextState.active)
    }
}
