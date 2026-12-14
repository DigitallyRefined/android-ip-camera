package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionDetectorCoreTest {
    private val w = MotionDetectorCore.GRID_W
    private val h = MotionDetectorCore.GRID_H

    private fun flat(v: Double) = DoubleArray(w * h) { v }
    private fun withBlob(base: Double, x0: Int, y0: Int, size: Int, v: Double) = flat(base).also { g ->
        for (y in y0 until y0 + size) for (x in x0 until x0 + size) g[y * w + x] = v
    }

    @Test fun staticSceneNeverTriggers() {
        val events = mutableListOf<Boolean>()
        val d = MotionDetectorCore(onMotion = { events += it })
        repeat(50) { d.processGrid(flat(100.0), it * 200L) }
        assertTrue(events.isEmpty())
    }

    @Test fun movingBlobTriggersThenClearsAfterHold() {
        val events = mutableListOf<Boolean>()
        val d = MotionDetectorCore(holdMs = 1_000, onMotion = { events += it })
        d.processGrid(flat(100.0), 0)
        // A person-sized blob moving across the frame for a few frames.
        for (i in 1..5) d.processGrid(withBlob(100.0, i * 4, 8, 6, 200.0), i * 200L)
        assertEquals(listOf(true), events)
        assertTrue(d.active)
        for (i in 6..20) d.processGrid(flat(100.0), i * 200L)
        assertEquals(listOf(true, false), events)
        assertFalse(d.active)
    }

    @Test fun lastMotionTimestampFollowsTheNewestPositiveFrame() {
        val d = MotionDetectorCore(holdMs = 1_000, onMotion = {})
        d.processGrid(flat(100.0), 0)
        for (i in 1..5) d.processGrid(withBlob(100.0, i * 4, 8, 6, 200.0), i * 200L)
        assertEquals(1_000L, d.lastMotionAtMs)
        d.processGrid(flat(100.0), 1_200L)
        assertEquals(1_000L, d.lastMotionAtMs)
    }

    @Test fun globalBrightnessShiftIsIgnored() {
        val events = mutableListOf<Boolean>()
        val d = MotionDetectorCore(onMotion = { events += it })
        d.processGrid(flat(100.0), 0)
        for (i in 1..10) d.processGrid(flat(100.0 + i * 8), i * 200L)   // auto-exposure ramp
        assertTrue(events.isEmpty())
    }

    @Test fun lightSwitchReseedsInsteadOfTriggering() {
        val events = mutableListOf<Boolean>()
        val d = MotionDetectorCore(onMotion = { events += it })
        d.processGrid(flat(40.0), 0)
        // Lamp on: most of the frame brightens unevenly (left much more than right).
        val lit = DoubleArray(w * h) { i -> if (i % w < w * 3 / 4) 200.0 else 60.0 }
        for (i in 1..5) d.processGrid(lit, i * 200L)
        assertTrue(events.isEmpty())
    }

    @Test fun offFrameTvScenesAreIgnored() {
        val events = mutableListOf<Boolean>()
        val d = MotionDetectorCore(onMotion = { events += it })
        d.processGrid(flat(40.0), 0)
        // TV light flickering across the room: big, uneven brightness jumps frame to frame.
        val levels = listOf(40.0, 15.0, 15.0, 95.0, 90.0, 25.0, 40.0, 110.0, 30.0, 40.0)
        levels.forEachIndexed { i, v ->
            val g = DoubleArray(w * h) { c -> v * (0.6 + 0.8 * (c % w) / w) }   // falls off across the room
            d.processGrid(g, (i + 1) * 200L)
        }
        assertTrue(events.isEmpty())
    }

    @Test fun motionStillDetectedAfterLightingChange() {
        val events = mutableListOf<Boolean>()
        val d = MotionDetectorCore(onMotion = { events += it })
        d.processGrid(flat(40.0), 0)
        d.processGrid(flat(90.0), 200)                       // lamp on
        for (i in 2..8) d.processGrid(flat(90.0), i * 200L)  // settle past the hold-off
        for (i in 9..12) d.processGrid(withBlob(90.0, i * 3, 8, 6, 200.0), i * 200L)
        assertEquals(listOf(true), events)
    }

    /** A just-opened camera: one region keeps changing as exposure and focus settle, then holds. */
    private fun settle(d: MotionDetectorCore, startMs: Long) {
        for (i in 0..15) d.processGrid(withBlob(40.0, 10, 10, 8, 40.0 + i * 12), startMs + i * 200L)
        for (i in 16..30) d.processGrid(withBlob(40.0, 10, 10, 8, 220.0), startMs + i * 200L)
    }

    @Test fun cameraSettlingIsIgnoredDuringWarmup() {
        val events = mutableListOf<Boolean>()
        val d = MotionDetectorCore(warmupMs = 4_000, onMotion = { events += it })
        settle(d, 0)
        assertTrue(events.isEmpty())
    }

    @Test fun cameraSettlingWouldTriggerWithoutWarmup() {
        val events = mutableListOf<Boolean>()
        val d = MotionDetectorCore(onMotion = { events += it })
        settle(d, 0)
        assertEquals(listOf(true), events)
    }

    @Test fun motionAfterWarmupStillTriggers() {
        val events = mutableListOf<Boolean>()
        val d = MotionDetectorCore(warmupMs = 4_000, onMotion = { events += it })
        settle(d, 0)
        // Someone walks through the settled scene (below the region that was settling).
        for (i in 31..35) {
            val g = withBlob(40.0, 10, 10, 8, 220.0)
            for (y in 18 until 24) for (x in i - 20 until i - 14) g[y * w + x] = 200.0
            d.processGrid(g, i * 200L)
        }
        assertEquals(listOf(true), events)
    }

    @Test fun resetRestartsWarmup() {
        val events = mutableListOf<Boolean>()
        val d = MotionDetectorCore(warmupMs = 4_000, onMotion = { events += it })
        settle(d, 0)
        d.reset()   // camera restarted
        settle(d, 60_000)
        assertTrue(events.isEmpty())
    }

    @Test fun sessionWarmupIsAnchoredToCameraStartNotTheFirstFrame() {
        val events = mutableListOf<Boolean>()
        val d = MotionDetectorCore(warmupMs = 4_000, onMotion = { events += it })
        d.startWarmup(10_000)                                  // camera session became ready
        d.processGrid(flat(100.0), 13_500)                     // first frame arrives late
        // The session warm-up is over even though the first frame arrived only 600 ms ago.
        d.processGrid(withBlob(100.0, 4, 8, 6, 200.0), 14_100)
        d.processGrid(withBlob(100.0, 8, 8, 6, 200.0), 14_300)
        assertEquals(listOf(true), events)
    }

    @Test fun warmupDoesNotEndAnActiveEvent() {
        val events = mutableListOf<Boolean>()
        val d = MotionDetectorCore(holdMs = 1_000, warmupMs = 4_000, onMotion = { events += it })
        d.processGrid(flat(100.0), 0)
        d.processGrid(flat(100.0), 4_000)   // let the opening warm-up finish
        for (i in 1..5) d.processGrid(withBlob(100.0, i * 4, 8, 6, 200.0), 4_000 + i * 200L)
        assertEquals(listOf(true), events)

        // Camera restarts while the event is still active. Settling frames must not report it as
        // cleared; the event ends normally once the warm-up is over and the hold has elapsed.
        d.startWarmup(5_000)
        for (i in 0..18) d.processGrid(flat(100.0), 5_200 + i * 200L)
        assertTrue(d.active)
        assertEquals(listOf(true), events)

        d.processGrid(flat(100.0), 9_000)
        assertFalse(d.active)
        assertEquals(listOf(true, false), events)
    }

    @Test fun clockGoingBackwardsDoesNotStallDetection() {
        val events = mutableListOf<Boolean>()
        val d = MotionDetectorCore(warmupMs = 4_000, onMotion = { events += it })
        d.processGrid(flat(100.0), 3_600_000)
        // Wall clock jumps back an hour: detection must not wait for it to catch up.
        for (i in 1..5) d.processGrid(withBlob(100.0, i * 4, 8, 6, 200.0), i * 200L)
        assertEquals(listOf(true), events)
    }

    @Test fun singleNoisyFrameIsNotMotion() {
        val events = mutableListOf<Boolean>()
        val d = MotionDetectorCore(onMotion = { events += it })
        d.processGrid(flat(100.0), 0)
        d.processGrid(withBlob(100.0, 10, 10, 6, 220.0), 200)
        d.processGrid(flat(100.0), 400)
        assertTrue(events.isEmpty())
    }

    @Test fun reseedKeepsActiveEventAndAbsorbsTheTorchStep() {
        val events = mutableListOf<Boolean>()
        val d = MotionDetectorCore(holdMs = 60_000, onMotion = { events += it })
        d.processGrid(flat(40.0), 0)
        for (i in 1..5) d.processGrid(withBlob(40.0, i * 4, 8, 6, 200.0), i * 200L)
        assertEquals(listOf(true), events)

        // Torch on: re-seeding must not end the motion event, and the bright frame becomes the
        // new baseline instead of being reported as more motion, even if the LED lands a frame later.
        d.reseed()
        d.processGrid(withBlob(40.0, 20, 8, 6, 200.0), 1_100)
        d.processGrid(flat(180.0), 1_300)
        for (i in 7..10) d.processGrid(flat(180.0), 1_100 + i * 200L)
        assertTrue(d.active)

        // Torch off again: the darkening is absorbed the same way rather than re-triggering motion.
        d.reseed()
        d.processGrid(flat(180.0), 3_000)
        d.processGrid(flat(40.0), 3_200)
        for (i in 17..20) d.processGrid(flat(40.0), 3_200 + (i - 16) * 200L)

        assertTrue(d.active)
        assertEquals(listOf(true), events)
    }
}
