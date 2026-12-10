package com.github.digitallyrefined.androidipcamera.helpers

import java.util.Locale

/** Builds recording file names with optional ML detection tags. */
object RecordingFilename {
    private const val MAX_TAGS = 12
    private const val MAX_TAG_LENGTH = 24
    private val NON_ALPHANUMERIC = Regex("[^a-z0-9]+")

    /** Normalises one ML label into a safe lower-case filename segment. */
    fun sanitizeTag(raw: String): String? {
        val tag = raw.trim()
            .lowercase(Locale.US)
            .replace(NON_ALPHANUMERIC, "-")
            .trim('-')
            .take(MAX_TAG_LENGTH)
            .trim('-')
        return tag.takeIf { it.isNotEmpty() }
    }

    /** Unique, filename-safe tags in detection order. */
    fun tags(labels: List<String>): List<String> =
        labels.mapNotNull(::sanitizeTag).distinct().take(MAX_TAGS)

    /**
     * Inserts the tags before the extension:
     * `2026-12-07-101500-motion.mp4` + `[person, dog]`
     * -> `2026-12-07-101500-motion-person-dog.mp4`.
     */
    fun append(baseName: String, labels: List<String>): String {
        val tags = tags(labels)
        if (tags.isEmpty()) return baseName
        val suffix = tags.joinToString("-")
        val dot = baseName.lastIndexOf('.')
        if (dot <= 0) return "$baseName-$suffix"
        return baseName.substring(0, dot) + "-" + suffix + baseName.substring(dot)
    }
}
