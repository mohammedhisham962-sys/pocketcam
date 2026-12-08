package com.pocketcam.camera.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.util.Base64
import android.util.LruCache
import org.webrtc.VideoFrame
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object ImageCodec {
    private val bitmapCache = object : LruCache<String, Bitmap>(24) {}

    fun encodeBitmapToDataUrl(bitmap: Bitmap, maxDim: Int = 720, quality: Int = 78): String {
        val w = max(1, bitmap.width)
        val h = max(1, bitmap.height)
        val scale = min(1f, maxDim.toFloat() / max(w, h).toFloat())
        val target = if (scale < 0.99f) {
            Bitmap.createScaledBitmap(
                bitmap,
                max(2, (w * scale).roundToInt()),
                max(2, (h * scale).roundToInt()),
                true
            )
        } else {
            bitmap
        }

        val out = ByteArrayOutputStream()
        target.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (target !== bitmap) {
            target.recycle()
        }
        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        return "data:image/jpeg;base64,$b64"
    }

    fun encodeVideoFrameToDataUrl(frame: VideoFrame, mirror: Boolean = false): String? {
        val i420 = frame.buffer.toI420() ?: return null
        return try {
            val safeW = i420.width and 1.inv()
            val safeH = i420.height and 1.inv()
            if (safeW < 4 || safeH < 4) return null

            val nv21 = ByteArray(safeW * safeH * 3 / 2)
            val yBuf = i420.dataY
            val uBuf = i420.dataU
            val vBuf = i420.dataV
            val yStride = i420.strideY
            val uStride = i420.strideU
            val vStride = i420.strideV

            var pos = 0
            for (r in 0 until safeH) {
                val rowBase = r * yStride
                for (c in 0 until safeW) {
                    nv21[pos++] = yBuf.get(rowBase + c)
                }
            }

            val halfW = safeW / 2
            val halfH = safeH / 2
            for (r in 0 until halfH) {
                val uRow = r * uStride
                val vRow = r * vStride
                for (c in 0 until halfW) {
                    nv21[pos++] = vBuf.get(vRow + c)
                    nv21[pos++] = uBuf.get(uRow + c)
                }
            }

            val rawJpeg = ByteArrayOutputStream()
            val yuv = YuvImage(nv21, ImageFormat.NV21, safeW, safeH, null)
            if (!yuv.compressToJpeg(Rect(0, 0, safeW, safeH), 88, rawJpeg)) {
                return null
            }

            val bytes = rawJpeg.toByteArray()
            val rawBmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val rot = ((frame.rotation % 360) + 360) % 360
            val transformed = if (rot != 0 || mirror) {
                val m = Matrix().apply {
                    if (rot != 0) postRotate(rot.toFloat())
                    if (mirror) postScale(-1f, 1f)
                }
                Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, m, true).also {
                    if (it !== rawBmp) rawBmp.recycle()
                }
            } else {
                rawBmp
            }

            try {
                encodeBitmapToDataUrl(transformed, maxDim = 720, quality = 78)
            } finally {
                transformed.recycle()
            }
        } catch (_: Exception) {
            null
        } finally {
            i420.release()
        }
    }

    fun decodeDataUrlBitmap(cacheKey: String, dataUrl: String): Bitmap? {
        if (dataUrl.isBlank()) return null
        bitmapCache.get(cacheKey)?.let { return it }
        val commaIdx = dataUrl.indexOf(',')
        if (commaIdx <= 0 || commaIdx >= dataUrl.length - 1) return null
        return try {
            val bytes = Base64.decode(dataUrl.substring(commaIdx + 1), Base64.DEFAULT)
            val opts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            var sample = 1
            while (opts.outWidth / sample > 960 || opts.outHeight / sample > 960) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)?.also { bmp ->
                bitmapCache.put(cacheKey, bmp)
            }
        } catch (_: Exception) {
            null
        }
    }
}
