package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Serves the web control panel's strings from `assets/ui/strings.<language>.json`.
 *
 * The language comes from the app's resources, so it follows the Android language settings
 * (including a per-app language when one is selected). Translation files use BCP 47 tags,
 * for example `strings.en.json` or `strings.pt-BR.json`; the bare language file is used
 * when a regional variant is not available, and English is the final fallback. Traditional
 * Chinese locales without a script (`zh-TW`, `zh-HK`, `zh-MO`) also try `strings.zh-Hant.json`.
 */
object UiStrings {
    private const val ASSET_PREFIX = "ui/strings."
    private const val FALLBACK_LANGUAGE = "en"

    fun currentLocale(context: Context): Locale {
        val appLocales = AppCompatDelegate.getApplicationLocales()
        if (!appLocales.isEmpty) {
            appLocales[0]?.let { return it }
        }
        val locales = context.resources.configuration.locales
        return if (locales.isEmpty) Locale.getDefault() else locales[0]
    }

    fun language(context: Context): String =
        currentLocale(context).language.ifBlank { FALLBACK_LANGUAGE }

    internal fun candidateAssets(locale: Locale): List<String> {
        val language = locale.language.ifBlank { FALLBACK_LANGUAGE }
        val tag = locale.toLanguageTag().replace(Regex("[^A-Za-z0-9-]"), "")
        return buildList {
            if (tag.isNotEmpty()) add("$ASSET_PREFIX$tag.json")
            // zh-TW/zh-HK/zh-MO carry no script tag but use the Traditional file.
            if (LocaleFallback.isTraditionalChinese(locale)) add("${ASSET_PREFIX}zh-Hant.json")
            if (language.isNotEmpty()) add("$ASSET_PREFIX$language.json")
            add("$ASSET_PREFIX$FALLBACK_LANGUAGE.json")
        }.distinct()
    }

    /** Returns the localized strings object, or a minimal English fallback if no asset exists. */
    fun json(context: Context): String {
        for (name in candidateAssets(currentLocale(context))) {
            readAsset(context, name)?.let { return it }
        }
        return """{"language":"$FALLBACK_LANGUAGE"}"""
    }

    private fun readAsset(context: Context, name: String): String? = try {
        context.assets.open(name).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    } catch (_: Exception) {
        null
    }
}
