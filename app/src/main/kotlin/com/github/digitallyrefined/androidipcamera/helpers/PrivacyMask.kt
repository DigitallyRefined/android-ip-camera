package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** One privacy-mask rectangle in the displayed (upright, cropped) picture space. */
data class MaskZone(
    val id: String = UUID.randomUUID().toString(),
    val label: String = "",
    val enabled: Boolean = true,
    val type: MaskType = MaskType.BLACKOUT,
    val x: Float = 0f,
    val y: Float = 0f,
    val width: Float = 0.25f,
    val height: Float = 0.25f,
    val pixelateSize: Int = 16,
    val blurRadius: Int = 10,
) {
    companion object {
        val DEFAULT = MaskZone()

        const val COORD_MIN = 0f
        const val COORD_MAX = 1f
        const val SIZE_MIN = 0.01f
        const val SIZE_MAX = 1f
        const val PIXELATE_MIN = 4
        const val PIXELATE_MAX = 64
        const val BLUR_MIN = 1
        const val BLUR_MAX = 50
        const val MAX_ZONES = 8
        const val MAX_LABEL_LENGTH = 40

        fun normalized(zone: MaskZone): MaskZone = zone.copy(
            label = zone.label.trim().take(MAX_LABEL_LENGTH),
            x = zone.x.coerceIn(COORD_MIN, COORD_MAX),
            y = zone.y.coerceIn(COORD_MIN, COORD_MAX),
            width = zone.width.coerceIn(SIZE_MIN, SIZE_MAX),
            height = zone.height.coerceIn(SIZE_MIN, SIZE_MAX),
            pixelateSize = zone.pixelateSize.coerceIn(PIXELATE_MIN, PIXELATE_MAX),
            blurRadius = zone.blurRadius.coerceIn(BLUR_MIN, BLUR_MAX),
        ).let { zone ->
            // Keep the rectangle inside the picture even when x/y + size overflow.
            val x = zone.x.coerceAtMost(COORD_MAX - SIZE_MIN)
            val y = zone.y.coerceAtMost(COORD_MAX - SIZE_MIN)
            val maxW = max(SIZE_MIN, COORD_MAX - x)
            val maxH = max(SIZE_MIN, COORD_MAX - y)
            zone.copy(
                x = x,
                y = y,
                width = zone.width.coerceIn(SIZE_MIN, min(SIZE_MAX, maxW)),
                height = zone.height.coerceIn(SIZE_MIN, min(SIZE_MAX, maxH)),
            )
        }
    }
}

enum class MaskType {
    BLACKOUT,
    PIXELATE,
    BLUR;

    companion object {
        fun parse(raw: String?): MaskType? = when (raw?.trim()?.lowercase()) {
            "blackout", "black", "solid" -> BLACKOUT
            "pixelate", "pixelated", "mosaic" -> PIXELATE
            "blur", "blurred" -> BLUR
            else -> null
        }
    }
}

/** Persisted privacy-mask settings shared by the service, encoders and web API. */
object PrivacySettings {    const val PREF_ENABLED = "masking_enabled"
    const val PREF_ZONES = "masking_zones"

    fun enabled(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF_ENABLED, false)

    fun enabled(context: Context): Boolean = enabled(prefs(context))

    fun zones(prefs: SharedPreferences): List<MaskZone> = parseZones(prefs.getString(PREF_ZONES, null))

    fun zones(context: Context): List<MaskZone> = zones(prefs(context))

    /** The zones that should be applied right now (empty when the master switch is off). */
    fun activeZones(context: Context): List<MaskZone> {
        val prefs = prefs(context)
        if (!enabled(prefs)) return emptyList()
        return zones(prefs).filter { it.enabled }
    }

    fun writeZones(prefs: SharedPreferences, zones: List<MaskZone>) {
        prefs.edit { putString(PREF_ZONES, toJson(zones)) }
    }

    fun parseZones(raw: String?): List<MaskZone> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            val out = ArrayList<MaskZone>(min(array.length(), MaskZone.MAX_ZONES))
            for (i in 0 until array.length()) {
                if (out.size >= MaskZone.MAX_ZONES) break
                val item = array.optJSONObject(i) ?: continue
                out.add(fromJson(item))
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun toJson(zones: List<MaskZone>): String {
        val array = JSONArray()
        zones.take(MaskZone.MAX_ZONES).forEach { array.put(toJsonObject(MaskZone.normalized(it))) }
        return array.toString()
    }

    private fun fromJson(item: JSONObject): MaskZone {
        val type = MaskType.parse(item.optString("type", "")) ?: MaskType.BLACKOUT
        return MaskZone.normalized(
            MaskZone(
                id = item.optString("id", "").takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
                label = item.optString("label", ""),
                enabled = item.optBoolean("enabled", true),
                type = type,
                x = item.optDouble("x", 0.0).toFloat(),
                y = item.optDouble("y", 0.0).toFloat(),
                width = item.optDouble("width", 0.25).toFloat(),
                height = item.optDouble("height", 0.25).toFloat(),
                pixelateSize = item.optInt("pixelateSize", 16),
                blurRadius = item.optInt("blurRadius", 10),
            ),
        )
    }

    private fun toJsonObject(zone: MaskZone): JSONObject = JSONObject().apply {
        put("id", zone.id)
        put("label", zone.label)
        put("enabled", zone.enabled)
        put("type", zone.type.name.lowercase())
        put("x", zone.x)
        put("y", zone.y)
        put("width", zone.width)
        put("height", zone.height)
        put("pixelateSize", zone.pixelateSize)
        put("blurRadius", zone.blurRadius)
    }

    private fun prefs(context: Context): SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(context)
}

/**
 * The cached active mask list read by frame paths. Updated only when settings change, so the
 * per-frame code never parses the JSON preference.
 */
object PrivacyMaskState {
    @Volatile var active: List<MaskZone> = emptyList()
        private set

    fun refresh(context: Context) {
        active = PrivacySettings.activeZones(context)
    }

    fun setForTest(zones: List<MaskZone>) {
        active = zones
    }
}

/**
 * Applies privacy masks to bitmaps and dense YUV420 buffers. The zones are normalised to the
 * displayed (upright, cropped, scaled) picture, which is the same space the web editor draws on.
 */
object PrivacyMasker {

    /** Returns the same bitmap when it is mutable, otherwise a masked ARGB copy. */
    fun applyBitmap(bitmap: Bitmap, zones: List<MaskZone>): Bitmap {
        if (zones.isEmpty() || bitmap.width < 2 || bitmap.height < 2) return bitmap
        val mutable = if (bitmap.isMutable) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, true) ?: return bitmap
        for (zone in zones) {
            if (!zone.enabled) continue
            val rect = pixelRect(zone, mutable.width, mutable.height)
            if (rect.width() < 1 || rect.height() < 1) continue
            when (zone.type) {
                MaskType.BLACKOUT -> Canvas(mutable).drawRect(
                    rect.left.toFloat(), rect.top.toFloat(),
                    rect.right.toFloat(), rect.bottom.toFloat(),
                    Paint().apply { color = Color.BLACK },
                )
                MaskType.PIXELATE -> pixelateBitmap(mutable, rect, zone.pixelateSize)
                MaskType.BLUR -> blurBitmap(mutable, rect, zone.blurRadius)
            }
        }
        return mutable
    }

    private data class RectI(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        fun width() = right - left
        fun height() = bottom - top
    }

    private fun pixelRect(zone: MaskZone, width: Int, height: Int): RectI {
        val z = MaskZone.normalized(zone)
        val left = (z.x * width).roundToInt().coerceIn(0, width - 1)
        val top = (z.y * height).roundToInt().coerceIn(0, height - 1)
        val right = ((z.x + z.width) * width).roundToInt().coerceIn(left + 1, width)
        val bottom = ((z.y + z.height) * height).roundToInt().coerceIn(top + 1, height)
        return RectI(left, top, right, bottom)
    }

    private fun pixelateBitmap(bitmap: Bitmap, rect: RectI, blockSize: Int) {
        val block = blockSize.coerceIn(2, max(2, min(rect.width(), rect.height())))
        val w = rect.width()
        val h = rect.height()
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, rect.left, rect.top, w, h)
        for (by in 0 until h step block) {
            for (bx in 0 until w step block) {
                val blockW = min(block, w - bx)
                val blockH = min(block, h - by)
                var a = 0L
                var r = 0L
                var g = 0L
                var b = 0L
                var count = 0
                for (y in by until by + blockH) {
                    val row = y * w
                    for (x in bx until bx + blockW) {
                        val p = pixels[row + x]
                        a += (p ushr 24) and 0xff
                        r += (p shr 16) and 0xff
                        g += (p shr 8) and 0xff
                        b += p and 0xff
                        count++
                    }
                }
                if (count == 0) continue
                val avg = ((a / count).toInt() shl 24) or
                    ((r / count).toInt() shl 16) or
                    ((g / count).toInt() shl 8) or
                    (b / count).toInt()
                for (y in by until by + blockH) {
                    val row = y * w
                    for (x in bx until bx + blockW) pixels[row + x] = avg
                }
            }
        }
        bitmap.setPixels(pixels, 0, w, rect.left, rect.top, w, h)
    }

    private fun blurBitmap(bitmap: Bitmap, rect: RectI, radius: Int) {
        val r = radius.coerceIn(1, 50)
        val w = rect.width()
        val h = rect.height()
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, rect.left, rect.top, w, h)
        val out = IntArray(pixels.size)
        // Separable box blur: horizontal pass into a temporary, vertical pass into out.
        val tmp = IntArray(pixels.size)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var a = 0L
                var rr = 0L
                var gg = 0L
                var bb = 0L
                var count = 0
                val from = max(0, x - r)
                val to = min(w - 1, x + r)
                for (sx in from..to) {
                    val p = pixels[row + sx]
                    a += (p ushr 24) and 0xff
                    rr += (p shr 16) and 0xff
                    gg += (p shr 8) and 0xff
                    bb += p and 0xff
                    count++
                }
                tmp[row + x] = ((a / count).toInt() shl 24) or
                    ((rr / count).toInt() shl 16) or
                    ((gg / count).toInt() shl 8) or
                    (bb / count).toInt()
            }
        }
        for (x in 0 until w) {
            for (y in 0 until h) {
                var a = 0L
                var rr = 0L
                var gg = 0L
                var bb = 0L
                var count = 0
                val from = max(0, y - r)
                val to = min(h - 1, y + r)
                for (sy in from..to) {
                    val p = tmp[sy * w + x]
                    a += (p ushr 24) and 0xff
                    rr += (p shr 16) and 0xff
                    gg += (p shr 8) and 0xff
                    bb += p and 0xff
                    count++
                }
                out[y * w + x] = ((a / count).toInt() shl 24) or
                    ((rr / count).toInt() shl 16) or
                    ((gg / count).toInt() shl 8) or
                    (bb / count).toInt()
            }
        }
        bitmap.setPixels(out, 0, w, rect.left, rect.top, w, h)
    }

    /**
     * Apply masks to a densely packed YUV420 buffer: NV12 (semiPlanar=true, interleaved U/V) or
     * I420 (semiPlanar=false, planar U then V).
     */
    fun applyDenseYuv(
        dst: ByteArray,
        width: Int,
        height: Int,
        semiPlanar: Boolean,
        zones: List<MaskZone>,
    ) {
        if (zones.isEmpty() || width < 2 || height < 2) return
        val ySize = width * height
        val cw = width / 2
        val ch = height / 2
        if (dst.size < ySize + cw * ch * 2) return
        for (zone in zones) {
            if (!zone.enabled) continue
            when (zone.type) {
                MaskType.BLACKOUT -> blackoutYuv(dst, width, height, semiPlanar, zone)
                MaskType.PIXELATE -> pixelateYuv(dst, width, height, semiPlanar, zone)
                MaskType.BLUR -> blurYuv(dst, width, height, semiPlanar, zone)
            }
        }
    }

    private fun blackoutYuv(
        dst: ByteArray,
        width: Int,
        height: Int,
        semiPlanar: Boolean,
        zone: MaskZone,
    ) {
        val r = pixelRect(zone, width, height)
        val ySize = width * height
        for (y in r.top until r.bottom) {
            val row = y * width
            for (x in r.left until r.right) dst[row + x] = 16.toByte()
        }
        val cw = width / 2
        val ch = height / 2
        val uOffset = ySize
        val vOffset = if (semiPlanar) ySize else ySize + cw * ch
        val cx0 = (r.left / 2).coerceIn(0, cw - 1)
        val cx1 = ((r.right + 1) / 2).coerceIn(cx0 + 1, cw)
        val cy0 = (r.top / 2).coerceIn(0, ch - 1)
        val cy1 = ((r.bottom + 1) / 2).coerceIn(cy0 + 1, ch)
        for (y in cy0 until cy1) {
            for (x in cx0 until cx1) {
                if (semiPlanar) {
                    val i = ySize + y * width + x * 2
                    dst[i] = 128.toByte()
                    dst[i + 1] = 128.toByte()
                } else {
                    dst[uOffset + y * cw + x] = 128.toByte()
                    dst[vOffset + y * cw + x] = 128.toByte()
                }
            }
        }
    }

    private fun pixelateYuv(
        dst: ByteArray,
        width: Int,
        height: Int,
        semiPlanar: Boolean,
        zone: MaskZone,
    ) {
        val r = pixelRect(zone, width, height)
        val block = zone.pixelateSize.coerceIn(2, max(2, min(r.width(), r.height())))
        val ySize = width * height
        for (by in r.top until r.bottom step block) {
            for (bx in r.left until r.right step block) {
                val bw = min(block, r.right - bx)
                val bh = min(block, r.bottom - by)
                var sum = 0L
                var count = 0
                for (y in by until by + bh) {
                    val row = y * width
                    for (x in bx until bx + bw) {
                        sum += dst[row + x].toInt() and 0xff
                        count++
                    }
                }
                if (count == 0) continue
                val avg = (sum / count).toInt().toByte()
                for (y in by until by + bh) {
                    val row = y * width
                    for (x in bx until bx + bw) dst[row + x] = avg
                }
            }
        }
        // Chroma blocks are half-size; use the same block in chroma pixels (minimum 1).
        val cw = width / 2
        val ch = height / 2
        val uOffset = ySize
        val vOffset = if (semiPlanar) ySize else ySize + cw * ch
        val cx0 = (r.left / 2).coerceIn(0, cw - 1)
        val cx1 = ((r.right + 1) / 2).coerceIn(cx0 + 1, cw)
        val cy0 = (r.top / 2).coerceIn(0, ch - 1)
        val cy1 = ((r.bottom + 1) / 2).coerceIn(cy0 + 1, ch)
        val cblock = max(1, block / 2)
        for (by in cy0 until cy1 step cblock) {
            for (bx in cx0 until cx1 step cblock) {
                val bw = min(cblock, cx1 - bx)
                val bh = min(cblock, cy1 - by)
                var u = 0L
                var v = 0L
                var count = 0
                for (y in by until by + bh) {
                    for (x in bx until bx + bw) {
                        if (semiPlanar) {
                            val i = uOffset + y * width + x * 2
                            u += dst[i].toInt() and 0xff
                            v += dst[i + 1].toInt() and 0xff
                        } else {
                            u += dst[uOffset + y * cw + x].toInt() and 0xff
                            v += dst[vOffset + y * cw + x].toInt() and 0xff
                        }
                        count++
                    }
                }
                if (count == 0) continue
                val ua = (u / count).toInt().toByte()
                val va = (v / count).toInt().toByte()
                for (y in by until by + bh) {
                    for (x in bx until bx + bw) {
                        if (semiPlanar) {
                            val i = uOffset + y * width + x * 2
                            dst[i] = ua
                            dst[i + 1] = va
                        } else {
                            dst[uOffset + y * cw + x] = ua
                            dst[vOffset + y * cw + x] = va
                        }
                    }
                }
            }
        }
    }

    private fun blurYuv(
        dst: ByteArray,
        width: Int,
        height: Int,
        semiPlanar: Boolean,
        zone: MaskZone,
    ) {
        val r = pixelRect(zone, width, height)
        val radius = zone.blurRadius.coerceIn(1, 50)
        val ySize = width * height
        blurPlane(dst, r.left, r.top, r.right, r.bottom, width, 1, radius)
        val cw = width / 2
        val ch = height / 2
        val uOffset = ySize
        val vOffset = if (semiPlanar) ySize else ySize + cw * ch
        val cx0 = (r.left / 2).coerceIn(0, cw - 1)
        val cx1 = ((r.right + 1) / 2).coerceIn(cx0 + 1, cw)
        val cy0 = (r.top / 2).coerceIn(0, ch - 1)
        val cy1 = ((r.bottom + 1) / 2).coerceIn(cy0 + 1, ch)
        if (semiPlanar) {
            blurInterleavedChroma(dst, uOffset, cx0, cy0, cx1, cy1, width, radius)
        } else {
            blurPlane(dst, cx0, cy0, cx1, cy1, cw, uOffset, radius)
            blurPlane(dst, cx0, cy0, cx1, cy1, cw, vOffset, radius)
        }
    }

    /** Box-blur a single plane region, using a separable pass with a temporary copy. */
    private fun blurPlane(
        dst: ByteArray,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        width: Int,
        baseOffset: Int,
        radius: Int,
    ) {
        val w = right - left
        val h = bottom - top
        if (w < 1 || h < 1) return
        val src = IntArray(w * h)
        var n = 0
        for (y in top until bottom) {
            val row = baseOffset + y * width
            for (x in left until right) src[n++] = dst[row + x].toInt() and 0xff
        }
        val tmp = IntArray(src.size)
        val out = IntArray(src.size)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var sum = 0
                var count = 0
                for (sx in max(0, x - radius)..min(w - 1, x + radius)) {
                    sum += src[row + sx]
                    count++
                }
                tmp[row + x] = sum / count
            }
        }
        for (x in 0 until w) {
            for (y in 0 until h) {
                var sum = 0
                var count = 0
                for (sy in max(0, y - radius)..min(h - 1, y + radius)) {
                    sum += tmp[sy * w + x]
                    count++
                }
                out[y * w + x] = sum / count
            }
        }
        n = 0
        for (y in top until bottom) {
            val row = baseOffset + y * width
            for (x in left until right) dst[row + x] = out[n++].toByte()
        }
    }

    /** Box-blur the interleaved U/V pairs of an NV12 chroma plane. */
    private fun blurInterleavedChroma(
        dst: ByteArray,
        baseOffset: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        rowWidth: Int,
        radius: Int,
    ) {
        val w = right - left
        val h = bottom - top
        if (w < 1 || h < 1) return
        val u = IntArray(w * h)
        val v = IntArray(w * h)
        var n = 0
        for (y in top until bottom) {
            val row = baseOffset + y * rowWidth
            for (x in left until right) {
                val i = row + x * 2
                u[n] = dst[i].toInt() and 0xff
                v[n] = dst[i + 1].toInt() and 0xff
                n++
            }
        }
        val uOut = IntArray(u.size)
        val vOut = IntArray(v.size)
        for (arr in listOf(u, v)) {
            val tmp = IntArray(arr.size)
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    var sum = 0
                    var count = 0
                    for (sx in max(0, x - radius)..min(w - 1, x + radius)) {
                        sum += arr[row + sx]
                        count++
                    }
                    tmp[row + x] = sum / count
                }
            }
            for (x in 0 until w) {
                for (y in 0 until h) {
                    var sum = 0
                    var count = 0
                    for (sy in max(0, y - radius)..min(h - 1, y + radius)) {
                        sum += tmp[sy * w + x]
                        count++
                    }
                    if (arr === u) uOut[y * w + x] = sum / count else vOut[y * w + x] = sum / count
                }
            }
        }
        n = 0
        for (y in top until bottom) {
            val row = baseOffset + y * rowWidth
            for (x in left until right) {
                val i = row + x * 2
                dst[i] = uOut[n].toByte()
                dst[i + 1] = vOut[n].toByte()
                n++
            }
        }
    }
}
