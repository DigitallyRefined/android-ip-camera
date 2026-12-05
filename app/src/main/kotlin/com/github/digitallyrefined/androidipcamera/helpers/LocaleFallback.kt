package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import java.util.Locale

/**
 * The app only ships `values-zh` (Simplified Chinese). Android does not match that
 * folder for Traditional Chinese locales such as `zh-Hant`/`zh-TW`, which would make
 * the UI fall back to English. Until a real Traditional translation exists, wrap
 * Chinese contexts with `zh-Hans` so they use the existing Simplified resources.
 */
object LocaleFallback {
    // app/build.gradle disables App Bundle language splits. Lint does not always pick
    // that up, so suppress its false positive for this deliberate locale fallback.
    @Suppress("AppBundleLocaleChanges")
    fun wrap(context: Context): Context {
        // Respect an explicit non-Chinese app language, including on older Android
        // versions where AppCompat applies it only to AppCompatActivity contexts.
        val appLocales = AppCompatDelegate.getApplicationLocales()
        if (!appLocales.isEmpty && appLocales[0]?.language != "zh") return context

        val locales = context.resources.configuration.locales
        if (locales.isEmpty || locales[0].language != "zh") return context

        val config = Configuration(context.resources.configuration)
        config.setLocale(Locale.forLanguageTag("zh-Hans"))
        return context.createConfigurationContext(config)
    }
}
