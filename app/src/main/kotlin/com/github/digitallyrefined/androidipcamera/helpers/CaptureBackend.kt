package com.github.digitallyrefined.androidipcamera.helpers

/**
 * A live camera backend feeding the H.264 encoder, plus a full-resolution still and basic controls.
 *  - CameraXCapture  — the global/modern default (works across phones; ImageAnalysis + ImageCapture).
 *  - Camera1Capture  — legacy fallback reaching 1920×1080 on old HALs where CameraX caps at 720p.
 * The service auto-picks one by hardware level (or a manual override) and talks to it through here.
 */
interface CaptureBackend {
    val width: Int
    val height: Int
    val ready: Boolean get() = true        // CameraX overrides (async bind); Camera1 is ready after start()
    /** Full-resolution JPEG; concurrent with the live stream where the hardware allows. */
    fun captureStill(onJpeg: (ByteArray?) -> Unit)
    /**
     * True only when THIS camera can drive the flash unit. Auxiliary lenses (ultra-wide, depth)
     * report no flash unit on many multi-lens phones — the caller must then route the torch
     * through a flash-capable camera instead of assuming setTorch() did anything.
     */
    val hasFlashUnit: Boolean get() = true
    fun getTorch(): Boolean
    fun setTorch(on: Boolean)
    fun setExposure(ev: Int)
    fun setZoom(ratio: Float)
    /**
     * Enables/disables the legacy live night profile in-place: the driver's slowest preview FPS
     * range and its night scene mode where supported. The default is a no-op for CameraX, which
     * uses the night profile only on the Camera1 live-video path.
     */
    fun setNightProfile(enabled: Boolean) {}

    /** Minimum FPS of the active live night profile, or null when it is not active. */
    val nightProfileMinFps: Int? get() = null

    fun triggerAutoFocus()
    /**
     * Manual focus. [distance] in 0f..1f is a normalized fixed focus distance
     * (0f = far/infinity, 1f = nearest). A negative value returns the camera to
     * continuous autofocus. Backends apply this on a best-effort basis.
     */
    fun setManualFocus(distance: Float)
    /**
     * Freezes the lens at its current position when [locked] is true, so continuous autofocus
     * stops hunting. Unlocking returns to the normal continuous autofocus mode. This is different
     * from [setManualFocus]: it does not move the lens to a new distance, it keeps whatever
     * position autofocus last found. Backends apply this on a best-effort basis.
     */
    fun setFocusLock(locked: Boolean)
    /**
     * The current lens focus distance in dioptres (0 = infinity), when the backend can report it.
     * Used to save where a lock was taken so it can be restored after a camera restart.
     */
    fun currentFocusDistance(): Float? = null
    /**
     * Re-applies a saved focus lock after the camera restarts. [distance] is the dioptre position
     * captured when the lock was taken, if known. [preserveCurrent] means the lens is still at a
     * good position from the just-stopped preview, so backends that cannot set a distance should
     * simply stop autofocus without moving the lens. Defaults to a plain lock.
     */
    fun restoreFocusLock(distance: Float?, preserveCurrent: Boolean = false) { setFocusLock(true) }
    fun stop()
}
