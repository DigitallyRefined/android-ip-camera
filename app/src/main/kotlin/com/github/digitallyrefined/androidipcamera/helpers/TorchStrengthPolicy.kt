package com.github.digitallyrefined.androidipcamera.helpers

/**
 * Pure decisions for the API 33+ torch-strength API.
 *
 * CameraControl.enableTorch is binary. Android 13 added
 * CameraManager.turnOnTorchWithStrengthLevel plus FLASH_INFO_STRENGTH_MAXIMUM_LEVEL, letting a
 * multi-level flash run below full power. The no-op ladder below keeps the existing binary torch
 * on devices (or requests) that cannot use the strength API.
 */
object TorchStrengthPolicy {
    /** The strength floor per the API 33 contract (FLASH_INFO_STRENGTH_DEFAULT_LEVEL is 1-based). */
    const val MIN_LEVEL = 1

    /** Persistence/UI bound; the device's real maximum always wins at apply time. */
    const val MAX_REQUESTED_LEVEL = 8

    fun isSupported(sdkInt: Int): Boolean = sdkInt >= 33

    /**
     * The level to request, or null for "don't call the strength API".
     * - API < 33 -> null.
     * - null/zero requested -> null (device default brightness).
     * - unknown max or max <= 1 -> null (binary torch already covers it).
     * - otherwise the request clamped into 1..deviceMax.
     */
    fun effectiveLevel(requestedStrength: Int?, deviceMaxLevel: Int?, sdkInt: Int): Int? {
        if (!isSupported(sdkInt)) return null
        val requested = requestedStrength ?: return null
        if (requested <= 0) return null
        val deviceMax = deviceMaxLevel ?: return null
        if (deviceMax <= MIN_LEVEL) return null
        return requested.coerceIn(MIN_LEVEL, deviceMax)
    }

    /** Sanitize a persisted/API value into 0..MAX_REQUESTED_LEVEL (0 = default). */
    fun sanitize(value: Int?): Int = (value ?: 0).coerceIn(0, MAX_REQUESTED_LEVEL)
}
