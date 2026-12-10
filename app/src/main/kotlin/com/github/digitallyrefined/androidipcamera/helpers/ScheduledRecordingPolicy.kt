package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import java.util.Calendar

/** Pure schedule window used by the Scheduled recording mode. */
object ScheduledRecordingPolicy {
    const val PREF_START = "recording_schedule_start"
    const val PREF_END = "recording_schedule_end"
    const val PREF_DAYS = "recording_schedule_days"

    const val DEFAULT_START = "22:00"
    const val DEFAULT_END = "06:00"
    const val DEFAULT_DAYS = MotionArmingPolicy.ALL_DAYS_MASK

    fun startMinute(prefs: SharedPreferences): Int =
        MotionArmingPolicy.parseClock(prefs.getString(PREF_START, DEFAULT_START), 22 * 60)

    fun endMinute(prefs: SharedPreferences): Int =
        MotionArmingPolicy.parseClock(prefs.getString(PREF_END, DEFAULT_END), 6 * 60)

    fun daysMask(prefs: SharedPreferences): Int =
        prefs.getInt(PREF_DAYS, DEFAULT_DAYS).let { if (it == 0) DEFAULT_DAYS else it and 0x7f }

    fun isActive(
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

    fun isActive(context: Context, calendar: Calendar = Calendar.getInstance()): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val (minute, day) = MotionArmingPolicy.nowMinuteAndDay(calendar)
        return isActive(startMinute(prefs), endMinute(prefs), daysMask(prefs), minute, day)
    }

    fun startText(prefs: SharedPreferences): String = MotionArmingPolicy.formatClock(startMinute(prefs))
    fun endText(prefs: SharedPreferences): String = MotionArmingPolicy.formatClock(endMinute(prefs))
}
