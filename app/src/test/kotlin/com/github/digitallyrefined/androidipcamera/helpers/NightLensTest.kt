package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NightLensTest {
    @Test
    fun `no night lens configured never switches`() {
        assertNull(NightLens.decide(dark = true, current = "0", nightCamera = null, dayCamera = null))
        assertNull(NightLens.decide(dark = false, current = "0:3", nightCamera = "", dayCamera = "0"))
        assertNull(NightLens.decide(dark = true, current = "0", nightCamera = "off", dayCamera = null))
    }

    @Test
    fun `dark switches to the night lens and remembers the current lens`() {
        assertEquals(
            NightLens.Switch(target = "0:3", rememberDay = "0"),
            NightLens.decide(dark = true, current = "0", nightCamera = "0:3", dayCamera = null),
        )
    }

    @Test
    fun `dark keeps the night lens when it is already selected`() {
        assertNull(NightLens.decide(dark = true, current = "0:3", nightCamera = "0:3", dayCamera = "0"))
    }

    @Test
    fun `light switches back to the remembered lens`() {
        assertEquals(
            NightLens.Switch(target = "0", rememberDay = null),
            NightLens.decide(dark = false, current = "0:3", nightCamera = "0:3", dayCamera = "0"),
        )
    }

    @Test
    fun `light keeps a lens the user picked during the night`() {
        assertNull(NightLens.decide(dark = false, current = "0:4", nightCamera = "0:3", dayCamera = "0"))
    }

    @Test
    fun `light without a remembered lens stays put`() {
        assertNull(NightLens.decide(dark = false, current = "0:3", nightCamera = "0:3", dayCamera = null))
        assertNull(NightLens.decide(dark = false, current = "0:3", nightCamera = "0:3", dayCamera = "0:3"))
    }

    @Test
    fun `unknown current lens is not remembered`() {
        assertEquals(
            NightLens.Switch(target = "0:3", rememberDay = null),
            NightLens.decide(dark = true, current = null, nightCamera = "0:3", dayCamera = null),
        )
    }

    @Test
    fun `normalize treats blank, off and none as disabled`() {
        assertNull(NightLens.normalize(null))
        assertNull(NightLens.normalize("  "))
        assertNull(NightLens.normalize("OFF"))
        assertNull(NightLens.normalize("none"))
        assertEquals("1:7", NightLens.normalize(" 1:7 "))
    }
}
