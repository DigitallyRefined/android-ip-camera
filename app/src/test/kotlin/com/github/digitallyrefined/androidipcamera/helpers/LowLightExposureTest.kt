package com.github.digitallyrefined.androidipcamera.helpers

import com.github.digitallyrefined.androidipcamera.helpers.LowLightExposure.Action
import com.github.digitallyrefined.androidipcamera.helpers.LowLightExposure.Capability
import com.github.digitallyrefined.androidipcamera.helpers.LowLightExposure.Manual
import com.github.digitallyrefined.androidipcamera.helpers.LowLightExposure.Sample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Simulates a camera whose video auto-exposure stops at 100 ms although it advertises a 5 fps floor.
 * [light] is the scene brightness: luma = light * exposure * gain, clipped to 0..255.
 */
class LowLightExposureTest {
    private val sensor = Capability(maxExposureMs = 500, minIso = 100, maxIso = 1600, maxBoost = 400)
    private val aeMaxNs = 100_000_000L
    private val aeMaxGain = 3200.0

    private inner class Scene(private val controller: LowLightExposure, var light: Double) {
        var now = 1_000L
        var manual: Manual? = null
        var switches = 0

        /** Luma auto-exposure reaches at its ceiling in this light. */
        private fun luma(exposureNs: Long, gain: Double) =
            (light * exposureNs / aeMaxNs * gain / aeMaxGain).coerceIn(0.0, 255.0).toFloat()

        fun sample(): Sample {
            val m = manual
            if (m != null) {
                return Sample(m.iso, m.boost, m.exposureNs, m.exposureNs, luma(m.exposureNs, m.iso * m.boost / 100.0), false, now)
            }
            // Auto-exposure aims for luma 110 and stops at 100 ms, gain 3200 (ISO 1600 * boost 200).
            val need = (110 / light).coerceAtMost(1.0)
            val exposure = (aeMaxNs * need.coerceAtLeast(0.05)).toLong()
            val iso = if (need >= 1.0) 1600 else (1600 * need).toInt().coerceAtLeast(100)
            return Sample(iso, 200, exposure, maxOf(exposure, 33_000_000L), (light * need).toFloat(), true, now)
        }

        fun run(seconds: Int) = repeat(seconds) {
            now += 1_000
            when (val action = controller.onSample(sample())) {
                Action.None -> Unit
                Action.Release -> { manual = null; switches++ }
                is Action.Apply -> { if (manual == null) switches++; manual = action.manual }
            }
        }
    }

    private fun scene(light: Double, targetMs: Int = 250) = Scene(LowLightExposure(targetMs, sensor), light)

    @Test
    fun `a dark scene at the auto-exposure ceiling gets the longer exposure`() {
        val scene = scene(light = 15.0)
        scene.run(2)
        assertNull(scene.manual)
        scene.run(4)
        val manual = scene.manual!!
        assertEquals(250_000_000L, manual.exposureNs)
        // Same total gain as auto-exposure, split into valid sensor and boost values.
        assertEquals(1600, manual.iso)
        assertTrue(manual.boost in 200..400)
        assertTrue("brighter than auto-exposure alone", scene.sample().luma!! >= 15f * 2.4f)
    }

    @Test
    fun `a bright scene is left to auto-exposure`() {
        val scene = scene(light = 400.0)
        scene.run(60)
        assertNull(scene.manual)
    }

    @Test
    fun `a dim scene that auto-exposure still handles is left alone`() {
        val scene = scene(light = 60.0)
        scene.run(60)
        assertNull(scene.manual)
    }

    @Test
    fun `gain drops before the picture gets too bright`() {
        val scene = scene(light = 30.0, targetMs = 500)
        scene.run(30)
        assertNotNull(scene.manual)
        assertTrue("luma ${scene.sample().luma}", scene.sample().luma!! in 50f..100f)
    }

    @Test
    fun `control returns when a light is switched on`() {
        val scene = scene(light = 15.0)
        scene.run(10)
        assertNotNull(scene.manual)
        scene.light = 2_000.0
        scene.run(4)
        assertNull(scene.manual)
    }

    @Test
    fun `control returns at a slow sunrise and does not flap`() {
        val scene = scene(light = 5.0)
        repeat(300) { scene.light *= 1.02; scene.run(1) }
        assertNull(scene.manual)
        assertEquals(2, scene.switches)
    }

    @Test
    fun `any constant light settles on one mode`() {
        for (targetMs in listOf(125, 250, 500)) {
            for (light in 1..300) {
                val scene = scene(light.toDouble(), targetMs)
                scene.run(300)
                assertTrue("$targetMs ms, light $light: ${scene.switches} switches", scene.switches <= 1)
            }
        }
    }

    @Test
    fun `lost request options are applied again`() {
        val scene = scene(light = 15.0)
        scene.run(10)
        val wanted = scene.manual
        // A rebind or focus command cleared the options, so the camera is back on auto-exposure.
        scene.manual = null
        scene.run(4)
        assertEquals(wanted, scene.manual)
    }

    @Test
    fun `release hands control back and waits before trying again`() {
        val controller = LowLightExposure(250, sensor)
        val scene = Scene(controller, light = 15.0)
        assertEquals(Action.None, controller.release(scene.now))
        scene.run(10)
        assertEquals(Action.Release, controller.release(scene.now))
        assertNull(controller.manual)
        scene.manual = null
        scene.run(9)
        assertNull(scene.manual)
        scene.run(10)
        assertNotNull(scene.manual)
    }

    @Test
    fun `an exposure auto-exposure already reaches is not worth the switch`() {
        val scene = scene(light = 15.0, targetMs = 110)
        scene.run(60)
        assertNull(scene.manual)
    }

    @Test
    fun `values stay inside the sensor limits`() {
        val controller = LowLightExposure(500, Capability(maxExposureMs = 200, minIso = 100, maxIso = 800))
        var last: Manual? = null
        for (second in 1..20L) {
            // This driver reports an AE sensitivity above the sensor's advertised maximum.
            val m = last
            val sample = Sample(m?.iso ?: 3550, m?.boost ?: 100, m?.exposureNs ?: 100_000_000L, m?.exposureNs ?: 100_000_000L, 5f, m == null, second * 1_000)
            (controller.onSample(sample) as? Action.Apply)?.let { last = it.manual }
        }
        assertEquals(Manual(200_000_000L, 800, 100), last)
    }

    @Test
    fun `exposure respects the sensor minimum`() {
        val controller = LowLightExposure(
            125,
            Capability(maxExposureMs = 500, minIso = 100, maxIso = 1600, minExposureMs = 200),
        )
        val scene = Scene(controller, light = 15.0)
        scene.run(10)
        assertEquals(200_000_000L, scene.manual!!.exposureNs)
    }

    @Test
    fun `effective exposure clamps to the sensor range`() {
        assertEquals(0, LowLightExposure.effectiveMs(0, sensor))
        assertEquals(250, LowLightExposure.effectiveMs(250, sensor))
        assertEquals(200, LowLightExposure.effectiveMs(500, Capability(maxExposureMs = 200, minIso = 100, maxIso = 800)))
        assertEquals(
            200,
            LowLightExposure.effectiveMs(
                125,
                Capability(maxExposureMs = 500, minIso = 100, maxIso = 800, minExposureMs = 200),
            ),
        )
    }

    @Test
    fun `missing telemetry never starts a manual exposure`() {
        val controller = LowLightExposure(250, sensor)
        for (second in 1..20L) {
            assertEquals(Action.None, controller.onSample(Sample(null, null, null, null, 5f, true, second * 1_000)))
            assertEquals(Action.None, controller.onSample(Sample(1600, 200, aeMaxNs, aeMaxNs, null, true, second * 1_000)))
        }
    }

    @Test
    fun `control values are parsed and clamped`() {
        assertEquals(0, LowLightExposure.parse("off"))
        assertEquals(0, LowLightExposure.parse("0"))
        assertEquals(250, LowLightExposure.parse(" 250 "))
        assertEquals(LowLightExposure.MIN_LIVE_MS, LowLightExposure.parse("5"))
        assertEquals(LowLightExposure.MAX_LIVE_MS, LowLightExposure.parse("5000"))
        assertNull(LowLightExposure.parse("-1"))
        assertNull(LowLightExposure.parse("bright"))
    }
}
