package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyMaskTest {

    @Test
    fun `zones normalise coordinates and effect bounds`() {
        val zone = MaskZone.normalized(
            MaskZone(
                x = -1f, y = 2f, width = 9f, height = 0.001f,
                pixelateSize = 999, blurRadius = -4, label = "  front door  ",
            ),
        )
        assertEquals(0f, zone.x, 0.0001f)
        assertEquals(MaskZone.COORD_MAX - MaskZone.SIZE_MIN, zone.y, 0.0001f)
        assertEquals(1f, zone.width, 0.0001f)
        assertEquals(MaskZone.SIZE_MIN, zone.height, 0.0001f)
        assertEquals(MaskZone.PIXELATE_MAX, zone.pixelateSize)
        assertEquals(MaskZone.BLUR_MIN, zone.blurRadius)
        assertEquals("front door", zone.label)
    }

    @Test
    fun `json round trip keeps zones and caps the list`() {
        val zones = (0 until 12).map { i ->
            MaskZone(
                id = "z$i",
                label = "zone $i",
                type = MaskType.entries[i % MaskType.entries.size],
                x = 0.1f * (i % 5),
                y = 0.05f * (i % 3),
                width = 0.2f,
                height = 0.3f,
                pixelateSize = 8 + i,
                blurRadius = 2 + i,
            )
        }
        val encoded = PrivacySettings.toJson(zones)
        val decoded = PrivacySettings.parseZones(encoded)
        assertEquals(MaskZone.MAX_ZONES, decoded.size)
        assertEquals("z0", decoded[0].id)
        assertEquals(MaskType.BLACKOUT, decoded[0].type)
        assertEquals(MaskType.PIXELATE, decoded[1].type)
        assertEquals(MaskType.BLUR, decoded[2].type)
    }

    @Test
    fun `malformed json is empty rather than throwing`() {
        assertTrue(PrivacySettings.parseZones("{not json").isEmpty())
        assertTrue(PrivacySettings.parseZones(null).isEmpty())
        assertTrue(PrivacySettings.parseZones("").isEmpty())
    }

    @Test
    fun `dense nv12 blackout sets neutral luma and chroma`() {
        val w = 16
        val h = 8
        val ySize = w * h
        val yuv = ByteArray(ySize + ySize / 2) { 200.toByte() }
        val zone = MaskZone(type = MaskType.BLACKOUT, x = 0f, y = 0f, width = 0.5f, height = 0.5f)
        PrivacyMasker.applyDenseYuv(yuv, w, h, true, listOf(zone))
        assertEquals(16, yuv[0].toInt() and 0xff)
        assertEquals(128, yuv[ySize + 0].toInt() and 0xff)
        assertEquals(128, yuv[ySize + 1].toInt() and 0xff)
        assertEquals(200, yuv[ySize - 1].toInt() and 0xff)
    }

}
