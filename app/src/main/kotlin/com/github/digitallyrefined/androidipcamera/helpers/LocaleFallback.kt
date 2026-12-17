package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import java.util.Locale

/**
 * The app ships Simplified (`values-zh`) and Traditional (`values-b+zh+Hant`) Chinese.
 * Region-only tags such as `zh-TW` or `zh-HK` carry no script, and older Android versions do
 * not always resolve them to the `Hant` folder, while other Chinese locales such as `zh-SG`
 * would otherwise fall back to English. Wrap Chinese contexts with an explicit `zh-Hant` or
 * `zh-Hans` locale so each one uses the matching resources.
 */
object LocaleFallback {
    private val TRADITIONAL_REGIONS = setOf("TW", "HK", "MO")

    /** True for Traditional Chinese locales: an explicit `Hant` script, or TW/HK/MO without a script. */
    fun isTraditionalChinese(locale: Locale?): Boolean {
        if (locale == null || locale.language != "zh") return false
        return when (locale.script) {
            "Hant" -> true
            "" -> locale.country in TRADITIONAL_REGIONS
            else -> false
        }
    }

    /** BCP 47 tag of the Chinese variant the app ships for [locale]: `zh-Hant` or `zh-Hans`. */
    fun chineseTag(locale: Locale): String =
        if (isTraditionalChinese(locale)) "zh-Hant" else "zh-Hans"

    // app/build.gradle disables App Bundle language splits. Lint does not always pick
    // that up, so suppress its false positive for this deliberate locale fallback.
    @Suppress("AppBundleLocaleChanges")
    fun wrap(context: Context): Context {
        // Respect an explicit non-Chinese app language, including on older Android
        // versions where AppCompat applies it only to AppCompatActivity contexts.
        val appLocales = AppCompatDelegate.getApplicationLocales()
        val appLocale = if (appLocales.isEmpty) null else appLocales[0]
        if (appLocale != null && appLocale.language != "zh") return context

        val locales = context.resources.configuration.locales
        if (locales.isEmpty || locales[0].language != "zh") return context

        // A Chinese per-app language (Simplified or Traditional) wins over the system variant.
        val config = Configuration(context.resources.configuration)
        config.setLocale(Locale.forLanguageTag(chineseTag(appLocale ?: locales[0])))
        return context.createConfigurationContext(config)
    }
}
