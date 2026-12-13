package com.github.digitallyrefined.androidipcamera.helpers

/** ApplicationExitInfo codes as names. Int literals, so lint's InlinedApi check stays quiet on older API levels. */
internal object ProcessExitReason {
    /** ApplicationExitInfo.REASON_* values. */
    private val REASON_NAMES = mapOf(
        0 to "UNKNOWN",
        1 to "EXIT_SELF",
        2 to "SIGNALED",
        3 to "LOW_MEMORY",
        4 to "CRASH",
        5 to "CRASH_NATIVE",
        6 to "ANR",
        7 to "INITIALIZATION_FAILURE",
        8 to "PERMISSION_CHANGE",
        9 to "EXCESSIVE_RESOURCE_USAGE",
        10 to "USER_REQUESTED",
        11 to "USER_STOPPED",
        12 to "DEPENDENCY_DIED",
        13 to "OTHER",
        14 to "FREEZER",
        15 to "PACKAGE_STATE_CHANGE",
        16 to "PACKAGE_UPDATED",
    )

    /** ActivityManager.RunningAppProcessInfo.IMPORTANCE_* values. */
    private val IMPORTANCE_NAMES = mapOf(
        100 to "FOREGROUND",
        125 to "FOREGROUND_SERVICE",
        200 to "VISIBLE",
        230 to "PERCEPTIBLE",
        300 to "SERVICE",
        325 to "TOP_SLEEPING",
        350 to "CANT_SAVE_STATE",
        400 to "CACHED",
        500 to "EMPTY",
        1000 to "GONE",
    )

    /** E.g. 14 -> "FREEZER (14)"; an unknown code -> "17". */
    fun reasonName(reason: Int): String = REASON_NAMES[reason]?.let { "$it ($reason)" } ?: reason.toString()

    /** E.g. 125 -> "FOREGROUND_SERVICE (125)"; an unknown value -> "126". */
    fun importanceName(importance: Int): String =
        IMPORTANCE_NAMES[importance]?.let { "$it ($importance)" } ?: importance.toString()

    /** The log line for the previous process's exit. */
    fun previousExitText(endedAtText: String, reason: Int, importance: Int, pid: Int, description: String?): String {
        val noteText = if (description.isNullOrBlank()) "no system note" else "system note: $description"
        return "Previous process (pid $pid) ended $endedAtText: reason ${reasonName(reason)}, " +
            "importance ${importanceName(importance)}; $noteText"
    }
}
