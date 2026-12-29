package com.qwzx6.nitid

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Recorte central para el zoom digital que supera el maximo optico de la camara.
 *
 * Usa [BitmapRegionDecoder] para decodificar solo la zona central (no la foto entera) y
 * conserva la orientacion EXIF, de modo que la original guardada sigue viendose bien.
 */
object ImageCrop {

    private const val MAX_CROP_PIXELS = 4_000_000L
    private const val QUALITY = 95

    fun centerCropToFile(source: File, dest: File, zoom: Float): Boolean {
        if (!source.exists()) return false
        dest.parentFile?.let { if (!it.exists()) it.mkdirs() }
        if (zoom <= 1.001f) {
            return try {
                source.copyTo(dest, overwrite = true)
                true
            } catch (t: Throwable) {
                false
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return false

        val cw = max(1, (w / zoom).roundToInt())
        val ch = max(1, (h / zoom).roundToInt())
        val left = (w - cw) / 2
        val top = (h - ch) / 2

        var sample = 1
        while ((cw / sample).toLong() * (ch / sample).toLong() > MAX_CROP_PIXELS) {
            sample *= 2
        }

        val partial = File(dest.parentFile, dest.name + ".parcial")
        var decoder: BitmapRegionDecoder? = null
        var bitmap: Bitmap? = null
        return try {
            if (partial.exists()) partial.delete()
            val regionDecoder = newDecoder(source)
            decoder = regionDecoder
            var attempt = 0
            while (attempt < 4 && bitmap == null) {
                try {
                    val options = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    bitmap = regionDecoder.decodeRegion(Rect(left, top, left + cw, top + ch), options)
                } catch (oom: OutOfMemoryError) {
                    sample *= 2
                }
                attempt++
            }
            val cropped = bitmap ?: return false
            var ok = false
            FileOutputStream(partial).use { out ->
                ok = cropped.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
            }
            if (!ok || !partial.exists() || partial.length() <= 0L) {
                if (partial.exists()) partial.delete()
                return false
            }
            copyExif(source, partial)
            if (dest.exists()) dest.delete()
            if (!partial.renameTo(dest)) {
                partial.copyTo(dest, overwrite = true)
                partial.delete()
            }
            true
        } catch (t: Throwable) {
            if (partial.exists()) partial.delete()
            false
        } finally {
            if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
            runCatching { decoder?.recycle() }
        }
    }

    @Suppress("DEPRECATION")
    private fun newDecoder(source: File): BitmapRegionDecoder =
        BitmapRegionDecoder.newInstance(source.absolutePath, false)

    private fun copyExif(source: File, dest: File) {
        try {
            val src = ExifInterface(source.absolutePath)
            val dst = ExifInterface(dest.absolutePath)
            val orientation = src.getAttribute(ExifInterface.TAG_ORIENTATION)
            if (!orientation.isNullOrBlank()) {
                dst.setAttribute(ExifInterface.TAG_ORIENTATION, orientation)
            }
            val dateTime = src.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            if (!dateTime.isNullOrBlank()) {
                dst.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dateTime)
            }
            dst.saveAttributes()
        } catch (t: Throwable) {
            // El JPEG ya es valido aunque no se pueda copiar el EXIF.
        }
    }
}
