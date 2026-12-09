package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import androidx.core.content.edit
import androidx.preference.PreferenceManager

/**
 * Night lens: switch to a different camera while the automatic night trigger says it is dark,
 * and back to the previous camera when it is light again.
 *
 * Some lenses behave badly in the dark (for example an internal glow or flare on one lens, or a
 * lens that is simply less sensitive), while another lens on the same phone is fine. This lets the
 * same automatic trigger that drives Night-sight, grayscale and the torch pick the lens as well.
 *
 * The switch happens only when the trigger crosses between light and dark, so a lens chosen by hand
 * in between is kept until the next transition, like the other temporary overrides.
 */
object NightLens {
    /** Camera id to use while dark; empty means the feature is off. */
    const val PREF_CAMERA = "night_lens_camera"

    /** Camera that was active before the night lens took over, restored when it is light again. */
    const val PREF_DAY_CAMERA = "night_lens_day_camera"

    /** What to do on a trigger transition. */
    data class Switch(
        /** Camera id to select. */
        val target: String,
        /** Camera id to remember for the morning, or null to forget the remembered one. */
        val rememberDay: String?,
    )

    fun nightCamera(context: Context): String? = normalize(prefs(context).getString(PREF_CAMERA, null))

    fun setNightCamera(context: Context, cameraId: String?) {
        val id = normalize(cameraId)
        prefs(context).edit {
            if (id == null) {
                remove(PREF_CAMERA)
                remove(PREF_DAY_CAMERA)
            } else {
                putString(PREF_CAMERA, id)
            }
        }
    }

    fun dayCamera(context: Context): String? = normalize(prefs(context).getString(PREF_DAY_CAMERA, null))

    fun setDayCamera(context: Context, cameraId: String?) {
        val id = normalize(cameraId)
        prefs(context).edit {
            if (id == null) remove(PREF_DAY_CAMERA) else putString(PREF_DAY_CAMERA, id)
        }
    }

    /** Empty, "off" and "none" all mean no night lens. */
    fun normalize(value: String?): String? {
        val v = value?.trim().orEmpty()
        return when {
            v.isEmpty() -> null
            v.equals("off", true) || v.equals("none", true) -> null
            else -> v
        }
    }

    /**
     * Pure decision for one trigger transition.
     *
     * Dark: switch to [nightCamera] (remembering [current]) unless it is already selected.
     * Light: switch back to [dayCamera] only while the night lens is still selected; if the user
     * picked another lens during the night, leave it alone and just forget the remembered lens.
     */
    fun decide(dark: Boolean, current: String?, nightCamera: String?, dayCamera: String?): Switch? {
        val night = normalize(nightCamera) ?: return null
        val now = normalize(current)
        val day = normalize(dayCamera)
        return if (dark) {
            if (now == night) null else Switch(target = night, rememberDay = now)
        } else {
            if (now == night && day != null && day != night) Switch(target = day, rememberDay = null) else null
        }
    }

    private fun prefs(context: Context) = PreferenceManager.getDefaultSharedPreferences(context)
}
