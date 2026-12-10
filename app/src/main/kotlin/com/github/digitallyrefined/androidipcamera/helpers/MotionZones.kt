package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

/** One motion-detection rectangle in the displayed (upright, cropped) picture space. */
data class MotionZone(
    val id: String = UUID.randomUUID().toString(),
    val label: String = "",
    val enabled: Boolean = true,
    val x: Float = 0f,
    val y: Float = 0f,
    val width: Float = 0.5f,
    val height: Float = 0.5f,
) {
    companion object {
        val DEFAULT = MotionZone()

        const val COORD_MIN = 0f
        const val COORD_MAX = 1f
        const val SIZE_MIN = 0.01f
        const val SIZE_MAX = 1f
        const val MAX_ZONES = 8
        const val MAX_LABEL_LENGTH = 40

        fun normalized(zone: MotionZone): MotionZone {
            val label = zone.label.trim().take(MAX_LABEL_LENGTH)
            val x = zone.x.coerceIn(COORD_MIN, COORD_MAX)
            val y = zone.y.coerceIn(COORD_MIN, COORD_MAX)
            return zone.copy(
                label = label,
                x = x.coerceAtMost(COORD_MAX - SIZE_MIN),
                y = y.coerceAtMost(COORD_MAX - SIZE_MIN),
            ).let {
                val maxW = max(MotionZone.SIZE_MIN, MotionZone.COORD_MAX - it.x)
                val maxH = max(MotionZone.SIZE_MIN, MotionZone.COORD_MAX - it.y)
                it.copy(
                    width = it.width.coerceIn(MotionZone.SIZE_MIN, min(MotionZone.SIZE_MAX, maxW)),
                    height = it.height.coerceIn(MotionZone.SIZE_MIN, min(MotionZone.SIZE_MAX, maxH)),
                )
            }
        }
    }
}

/** Persisted motion-zone settings. */
object MotionZoneSettings {
    const val PREF_ZONES = "motion_zones"

    fun zones(prefs: SharedPreferences): List<MotionZone> = parseZones(prefs.getString(PREF_ZONES, null))

    fun zones(context: Context): List<MotionZone> = zones(prefs(context))

    fun writeZones(prefs: SharedPreferences, zones: List<MotionZone>) {
        prefs.edit { putString(PREF_ZONES, toJson(zones)) }
    }

    fun parseZones(raw: String?): List<MotionZone> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            val out = ArrayList<MotionZone>(min(array.length(), MotionZone.MAX_ZONES))
            for (i in 0 until array.length()) {
                if (out.size >= MotionZone.MAX_ZONES) break
                val item = array.optJSONObject(i) ?: continue
                out.add(
                    MotionZone.normalized(
                        MotionZone(
                            id = item.optString("id", "").takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
                            label = item.optString("label", ""),
                            enabled = item.optBoolean("enabled", true),
                            x = item.optDouble("x", 0.0).toFloat(),
                            y = item.optDouble("y", 0.0).toFloat(),
                            width = item.optDouble("width", 0.5).toFloat(),
                            height = item.optDouble("height", 0.5).toFloat(),
                        ),
                    ),
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun toJson(zones: List<MotionZone>): String {
        val array = JSONArray()
        zones.take(MotionZone.MAX_ZONES).forEach { zone ->
            val z = MotionZone.normalized(zone)
            array.put(
                JSONObject().apply {
                    put("id", z.id)
                    put("label", z.label)
                    put("enabled", z.enabled)
                    put("x", z.x)
                    put("y", z.y)
                    put("width", z.width)
                    put("height", z.height)
                },
            )
        }
        return array.toString()
    }

    private fun prefs(context: Context): SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(context)
}

/** Published motion-session state for /info.json and the web UI. */
object MotionSessionState {
    @Volatile var active: Boolean = false
}

/**
 * Pure arming verdict for detection events under a time-of-day schedule and day-of-week mask.
 * Minute-of-day is 0..1439; a window that wraps midnight arms across the boundary; start == end
 * arms all day.
 */
object MotionArmingPolicy {
    const val ALL_DAYS_MASK = 127

    fun parseClock(raw: String?, fallback: Int): Int {
        val text = raw?.trim() ?: return fallback
        val parts = text.split(':')
        if (parts.size != 2) return fallback
        val hour = parts[0].toIntOrNull() ?: return fallback
        val minute = parts[1].toIntOrNull() ?: return fallback
        if (hour !in 0..23 || minute !in 0..59) return fallback
        return hour * 60 + minute
    }

    fun formatClock(minutesOfDay: Int): String {
        val m = minutesOfDay.coerceIn(0, 1439)
        return String.format(java.util.Locale.US, "%02d:%02d", m / 60, m % 60)
    }

    fun dayBit(isoDayIndex: Int): Int = 1 shl isoDayIndex.coerceIn(0, 6)

    fun isArmedDay(daysMask: Int, isoDayIndex: Int): Boolean = (daysMask and dayBit(isoDayIndex)) != 0

    fun toggleDay(daysMask: Int, isoDayIndex: Int): Int {
        val toggled = daysMask xor dayBit(isoDayIndex)
        return if (toggled == 0) daysMask else toggled
    }

    fun isArmed(
        detectionEnabled: Boolean,
        scheduleEnabled: Boolean,
        startMinute: Int,
        endMinute: Int,
        minuteOfDay: Int,
        daysMask: Int,
        isoDayIndex: Int,
    ): Boolean {
        if (!detectionEnabled) return false
        if (!scheduleEnabled) return true
        if (!isArmedDay(daysMask, isoDayIndex)) return false
        if (startMinute == endMinute) return true
        return if (startMinute < endMinute) {
            minuteOfDay in startMinute until endMinute
        } else {
            minuteOfDay >= startMinute || minuteOfDay < endMinute
        }
    }

    /** Current local minute-of-day and ISO day index (Monday = 0). */
    fun nowMinuteAndDay(calendar: Calendar = Calendar.getInstance()): Pair<Int, Int> {
        val minute = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        val isoDay = (calendar.get(Calendar.DAY_OF_WEEK) + 5) % 7
        return minute to isoDay
    }
}

/**
 * One motion session: recurring motion is one event. The tracker only groups episodes; the caller
 * owns the notification, ONVIF state and recording side effects.
 */
class MotionSessionTracker {
    private var open = false
    private var lastMotionAtMs = 0L

    val active: Boolean get() = open

    /** Returns true when a session just opened. */
    fun onMotion(nowMs: Long): Boolean {
        lastMotionAtMs = nowMs
        if (open) return false
        open = true
        return true
    }

    fun onMotionEnd(nowMs: Long) {
        lastMotionAtMs = nowMs
    }

    /** Returns true when the quiet time elapsed and the session just closed. */
    fun tick(nowMs: Long, cooldownMs: Long): Boolean {
        if (!open) return false
        if (nowMs - lastMotionAtMs < cooldownMs.coerceAtLeast(0)) return false
        open = false
        return true
    }

    fun close(): Boolean {
        if (!open) return false
        open = false
        return true
    }
}

/**
 * Maps a motion zone from the displayed picture (rotation, mirror and crop applied) back to the
 * raw sensor frame where [MotionDetectorCore] samples luma. All transforms are axis-aligned, so a
 * rectangle stays a rectangle.
 */
object MotionZoneMapper {
    data class NormRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    fun toSensorRect(
        zone: MotionZone,
        rotationDegrees: Int,
        mirror: Boolean,
        crop: CropRegion?,
    ): NormRect {
        val z = MotionZone.normalized(zone)
        val x0 = if (crop != null) crop.left + z.x * crop.width else z.x
        val y0 = if (crop != null) crop.top + z.y * crop.height else z.y
        val x1 = if (crop != null) crop.left + (z.x + z.width) * crop.width else z.x + z.width
        val y1 = if (crop != null) crop.top + (z.y + z.height) * crop.height else z.y + z.height

        val rotation = ((rotationDegrees % 360) + 360) % 360
        var u0: Float
        var u1: Float
        var v0: Float
        var v1: Float
        when (rotation) {
            90 -> {
                u0 = y0; u1 = y1
                v0 = 1f - x1; v1 = 1f - x0
            }
            180 -> {
                u0 = 1f - x1; u1 = 1f - x0
                v0 = 1f - y1; v1 = 1f - y0
            }
            270 -> {
                u0 = 1f - y1; u1 = 1f - y0
                v0 = x0; v1 = x1
            }
            else -> {
                u0 = x0; u1 = x1
                v0 = y0; v1 = y1
            }
        }
        if (mirror) {
            val m0 = 1f - u1
            val m1 = 1f - u0
            u0 = m0; u1 = m1
        }
        return NormRect(
            left = u0.coerceIn(0f, 1f),
            top = v0.coerceIn(0f, 1f),
            right = u1.coerceIn(0f, 1f),
            bottom = v1.coerceIn(0f, 1f),
        )
    }

    fun cellMask(
        rects: List<NormRect>,
        cols: Int,
        rows: Int,
    ): ByteArray? {
        if (rects.isEmpty()) return null
        val mask = ByteArray(cols * rows)
        var any = false
        for (r in rects) {
            if (r.right <= 0f || r.bottom <= 0f || r.left >= 1f || r.top >= 1f) continue
            val left = r.left.coerceIn(0f, 1f)
            val right = r.right.coerceIn(0f, 1f)
            val top = r.top.coerceIn(0f, 1f)
            val bottom = r.bottom.coerceIn(0f, 1f)
            for (cy in 0 until rows) {
                val centerY = (cy + 0.5f) / rows
                if (centerY < top || centerY >= bottom) continue
                for (cx in 0 until cols) {
                    val centerX = (cx + 0.5f) / cols
                    if (centerX >= left && centerX < right) {
                        mask[cy * cols + cx] = 1
                        any = true
                    }
                }
            }
        }
        if (!any) {
            // A zone thinner than a cell still watches the cell its center falls in.
            val r = rects.first()
            val cx = (((r.left + r.right) / 2f) * cols).toInt().coerceIn(0, cols - 1)
            val cy = (((r.top + r.bottom) / 2f) * rows).toInt().coerceIn(0, rows - 1)
            mask[cy * cols + cx] = 1
        }
        return mask
    }
}
