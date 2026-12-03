package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class UiStringsTest {
    @Test
    fun `regional english falls back to the base language file`() {
        assertEquals(
            listOf("ui/strings.en-GB.json", "ui/strings.en.json"),
            UiStrings.candidateAssets(Locale.forLanguageTag("en-GB"))
        )
    }

    @Test
    fun `regional translation prefers the full tag before the base language`() {
        assertEquals(
            listOf("ui/strings.pt-BR.json", "ui/strings.pt.json", "ui/strings.en.json"),
            UiStrings.candidateAssets(Locale.forLanguageTag("pt-BR"))
        )
    }

    @Test
    fun `untranslated language falls back to english`() {
        assertEquals(
            listOf("ui/strings.fr.json", "ui/strings.en.json"),
            UiStrings.candidateAssets(Locale.forLanguageTag("fr"))
        )
    }
}
