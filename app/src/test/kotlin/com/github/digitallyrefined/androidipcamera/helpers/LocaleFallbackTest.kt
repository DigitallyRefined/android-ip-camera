package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class LocaleFallbackTest {
    @Test
    fun `traditional chinese locales are detected by script or region`() {
        listOf("zh-Hant", "zh-Hant-HK", "zh-TW", "zh-HK", "zh-MO", "zh-Hant-CN").forEach {
            assertTrue(it, LocaleFallback.isTraditionalChinese(Locale.forLanguageTag(it)))
        }
    }

    @Test
    fun `simplified and non chinese locales are not traditional`() {
        listOf("zh", "zh-Hans", "zh-CN", "zh-SG", "zh-Hans-TW", "en-TW", "en").forEach {
            assertFalse(it, LocaleFallback.isTraditionalChinese(Locale.forLanguageTag(it)))
        }
    }

    @Test
    fun `chinese tag maps to the shipped variant`() {
        assertEquals("zh-Hant", LocaleFallback.chineseTag(Locale.forLanguageTag("zh-TW")))
        assertEquals("zh-Hans", LocaleFallback.chineseTag(Locale.forLanguageTag("zh-CN")))
        assertEquals("zh-Hans", LocaleFallback.chineseTag(Locale.forLanguageTag("zh")))
    }
}
