package com.github.digitallyrefined.androidipcamera.helpers

import java.nio.ByteBuffer

/**
 * Fast chroma copy for the byte-buffer H.264 path. When the encoder's input image is NV12 (its U
 * and V plane buffers alias one interleaved UVUV… block), each chroma row is assembled once and
 * written with one bulk put, instead of reading the destination row back and writing U and V
 * pixel by pixel. The source U and V planes are read through their own buffers, so the camera's
 * chroma order (NV12 or NV21) does not matter.
 */
object ChromaInterleave {

    /**
     * True when writing byte 1 of [u] changes byte 0 of [v], i.e. V sits one byte after U in the
     * same memory: NV12. Probes with a write and restores the original byte.
     */
    fun isNv12(u: ByteBuffer, v: ByteBuffer): Boolean {
        if (u.isReadOnly || u.limit() < 2 || v.limit() < 1) return false
        val original = u.get(1)
        val probe = (v.get(0).toInt() xor 0x5A).toByte()
        return try {
            u.put(1, probe)
            v.get(0) == probe
        } finally {
            // Never leave the probe byte in the codec's input image, even if a get/put throws.
            u.put(1, original)
        }
    }

    /** Reusable row buffers; one per encoder, used from the feed thread only. */
    class Scratch {
        internal var u = ByteArray(0)
        internal var v = ByteArray(0)
        internal var out = ByteArray(0)
    }

    /**
     * Copy a [w]×[h] chroma block from source planes [srcU]/[srcV] (row strides [srcURow]/[srcVRow],
     * pixel stride [srcPix] for both) into an NV12 destination whose U plane buffer is [dstU] and V
     * plane buffer is [dstV], row stride [dstRow]. Returns false, possibly after writing some rows,
     * when a buffer is too short; the caller then copies the whole block another way.
     */
    fun copyToNv12(
        srcU: ByteBuffer, srcURow: Int,
        srcV: ByteBuffer, srcVRow: Int,
        srcPix: Int,
        dstU: ByteBuffer, dstV: ByteBuffer, dstRow: Int,
        w: Int, h: Int,
        scratch: Scratch,
    ): Boolean {
        if (w <= 0 || h <= 0 || srcPix < 1) return w >= 0 && h >= 0
        val need = (w - 1) * srcPix + 1
        if (scratch.u.size < need) scratch.u = ByteArray(need)
        if (scratch.v.size < need) scratch.v = ByteArray(need)
        if (scratch.out.size < 2 * w) scratch.out = ByteArray(2 * w)
        val u = scratch.u
        val v = scratch.v
        val out = scratch.out
        for (row in 0 until h) {
            val uPos = row * srcURow
            val vPos = row * srcVRow
            if (uPos + need > srcU.limit() || vPos + need > srcV.limit()) return false
            srcU.position(uPos); srcU.get(u, 0, need)
            srcV.position(vPos); srcV.get(v, 0, need)
            var s = 0
            var o = 0
            while (o < 2 * w) {
                out[o] = u[s]
                out[o + 1] = v[s]
                o += 2
                s += srcPix
            }
            val dPos = row * dstRow
            if (dPos > dstU.limit()) return false
            val room = dstU.limit() - dPos
            dstU.position(dPos)
            if (room >= 2 * w) {
                dstU.put(out, 0, 2 * w)
            } else if (room == 2 * w - 1) {
                // The U plane view ends on the last U sample; the final V goes through the V plane.
                dstU.put(out, 0, room)
                val vIndex = dPos + 2 * (w - 1)
                if (vIndex >= dstV.limit()) return false
                dstV.put(vIndex, out[2 * w - 1])
            } else {
                return false
            }
        }
        return true
    }
}
