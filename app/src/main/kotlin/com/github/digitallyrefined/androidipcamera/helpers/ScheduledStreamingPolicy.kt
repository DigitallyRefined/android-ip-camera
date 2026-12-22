package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import java.util.Calendar

/** Pure schedule window used by Scheduled streaming to gate the media routes. */
object ScheduledStreamingPolicy {
    const val PREF_ENABLED = "streaming_schedule_enabled"
    const val PREF_START = "streaming_schedule_start"
    const val PREF_END = "streaming_schedule_end"
    const val PREF_DAYS = "streaming_schedule_days"

    const val DEFAULT_START = "08:00"
    const val DEFAULT_END = "18:00"
    const val DEFAULT_DAYS = MotionArmingPolicy.ALL_DAYS_MASK

    fun isEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(PREF_ENABLED, false)

    fun isEnabled(context: Context): Boolean =
        isEnabled(PreferenceManager.getDefaultSharedPreferences(context))

    fun startMinute(prefs: SharedPreferences): Int =
        MotionArmingPolicy.parseClock(prefs.getString(PREF_START, DEFAULT_START), 8 * 60)

    fun endMinute(prefs: SharedPreferences): Int =
        MotionArmingPolicy.parseClock(prefs.getString(PREF_END, DEFAULT_END), 18 * 60)

    fun daysMask(prefs: SharedPreferences): Int =
        prefs.getInt(PREF_DAYS, DEFAULT_DAYS).let { if (it == 0) DEFAULT_DAYS else it and 0x7f }

    fun isWindowActive(
        startMinute: Int,
        endMinute: Int,
        daysMask: Int,
        minuteOfDay: Int,
        isoDayIndex: Int,
    ): Boolean {
        if (!MotionArmingPolicy.isArmedDay(daysMask, isoDayIndex)) return false
        if (startMinute == endMinute) return true
        return if (startMinute < endMinute) {
            minuteOfDay in startMinute until endMinute
        } else {
            minuteOfDay >= startMinute || minuteOfDay < endMinute
        }
    }

    /** Pure window check, matching [ScheduledRecordingPolicy.isActive]. */
    fun isActive(
        startMinute: Int,
        endMinute: Int,
        daysMask: Int,
        minuteOfDay: Int,
        isoDayIndex: Int,
    ): Boolean = isWindowActive(startMinute, endMinute, daysMask, minuteOfDay, isoDayIndex)

    /** True while the schedule is enabled and the current time is inside its window. */
    fun isActive(context: Context, calendar: Calendar = Calendar.getInstance()): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        return isEnabled(prefs) && isWindowActive(context, calendar)
    }

    fun isWindowActive(context: Context, calendar: Calendar = Calendar.getInstance()): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val (minute, day) = MotionArmingPolicy.nowMinuteAndDay(calendar)
        return isWindowActive(startMinute(prefs), endMinute(prefs), daysMask(prefs), minute, day)
    }

    fun startText(prefs: SharedPreferences): String = MotionArmingPolicy.formatClock(startMinute(prefs))
    fun endText(prefs: SharedPreferences): String = MotionArmingPolicy.formatClock(endMinute(prefs))
}
