package com.github.digitallyrefined.androidipcamera.helpers

import org.json.JSONObject

/**
 * Builds the recording status object shared by the `/record/status` endpoint and the
 * `status.record` field in `/info.json`. [recorderStatus] carries the recorder's own fields
 * (`recording`, `uri`, `durationMs`, `width`, `height`).
 */
internal fun recordingStatusJson(
    recorderStatus: JSONObject,
    mode: String,
    notifyOnMotion: Boolean,
    recordingScheduleActive: Boolean,
    lastError: String?,
): JSONObject = JSONObject(recorderStatus.toString()).apply {
    put("mode", mode)
    put("notifyOnMotion", notifyOnMotion)
    put("recordingScheduleActive", recordingScheduleActive)
    put("lastError", lastError ?: JSONObject.NULL)
}

/**
 * Builds the `/info.json` `status` object: the live recording state plus the device health
 * readings shown in the web UI status badge.
 */
internal fun deviceStatusJson(
    record: JSONObject,
    batteryPercent: Int,
    charging: Boolean,
    wifiStrength: Int,
    temperatureC: Double?,
    focusState: String? = null,
    isBatteryOptimizationEnabled: Boolean = false,
): JSONObject = JSONObject().apply {
    put("record", record)
    put("batteryPercent", batteryPercent)
    put("charging", charging)
    put("wifiStrength", wifiStrength)
    put("temperatureC", temperatureC ?: JSONObject.NULL)
    put("focusState", focusState ?: JSONObject.NULL)
    put("isBatteryOptimizationEnabled", isBatteryOptimizationEnabled)
}
