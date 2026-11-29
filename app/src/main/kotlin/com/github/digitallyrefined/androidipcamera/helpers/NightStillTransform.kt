package com.github.digitallyrefined.androidipcamera.helpers

import android.graphics.Bitmap
import android.graphics.Matrix

/**
 * Normalizes CameraX night-still JPEGs to the stream's orientation. The normal video pipeline
 * deliberately ignores sensor orientation and applies only the user's rotate= control, so a night
 * still must match the stream's shape rather than the display's target rotation.
 *
 * CameraX's [androidx.camera.core.ImageInfo.rotationDegrees] describes how to rotate the pixels for
 * the requested target rotation. It does not mean the JPEG pixels were already rotated. Applying
 * its inverse unconditionally rotated landscape sensor JPEGs into portrait on some devices (and
 * could exceed the H.264 encoder's height limit). Only rotate when the still's shape disagrees with
 * the stream's shape.
 */
object NightStillTransform {
    fun correctionDegrees(
        rotationDegrees: Int,
        imageWidth: Int,
        imageHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
    ): Int {
        if (imageWidth <= 0 || imageHeight <= 0) return 0
        // A missing/unknown target means "leave the still in its own orientation".
        if (targetWidth <= 0 || targetHeight <= 0) return 0
        val imageLandscape = imageWidth >= imageHeight
        val targetLandscape = targetWidth >= targetHeight
        if (imageLandscape == targetLandscape) return 0
        // Both quarter turns swap the orientation; follow CameraX's direction when it gives one.
        val normalized = ((rotationDegrees % 360) + 360) % 360
        return if (normalized == 90 || normalized == 270) normalized else 90
    }

    /** Rotate [bitmap] so its shape matches the stream, recycling it if changed. */
    fun toTargetOrientation(
        bitmap: Bitmap,
        rotationDegrees: Int,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap {
        val correction = correctionDegrees(
            rotationDegrees,
            bitmap.width,
            bitmap.height,
            targetWidth,
            targetHeight,
        )
        if (correction == 0) return bitmap
        return try {
            val matrix = Matrix().apply { postRotate(correction.toFloat()) }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated !== bitmap) bitmap.recycle()
            rotated
        } catch (_: Exception) {
            bitmap
        }
    }
}
