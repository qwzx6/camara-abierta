package com.qwzx6.nitid

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import kotlin.math.max

/**
 * Decodifica JPEG reduciendo la resolución para no cargar 12 MP completos en memoria.
 * Si falta memoria, reintenta con más reducción; nunca lanza OutOfMemoryError.
 *
 * Además aplica la orientación EXIF: la cámara suele guardar los píxeles "en horizontal" y
 * anotar en el EXIF cuánto hay que girarlos. Así la original y la mejorada (que conserva el
 * mismo EXIF) se ven siempre en la misma posición.
 */
object ImageDecode {

    fun decode(path: String, maxDimension: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0) return null

            var sample = 1
            while (max(width, height) / (sample * 2) >= maxDimension) sample *= 2

            var result: Bitmap? = null
            var attempt = 0
            while (attempt < 3 && result == null) {
                try {
                    val options = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    result = BitmapFactory.decodeFile(path, options)
                } catch (oom: OutOfMemoryError) {
                    sample *= 2
                }
                attempt++
            }
            val decoded = result ?: return null
            applyExifOrientation(path, decoded)
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * Igual que [decode], pero garantiza que el lado mayor del mapa de bits no supera
     * [maxDimension]. Se usa antes de aplicar la IA para acotar la memoria.
     */
    fun decodeBounded(path: String, maxDimension: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0) return null

            var sample = 1
            while (max(width, height) / sample > maxDimension) sample *= 2

            var result: Bitmap? = null
            var attempt = 0
            while (attempt < 3 && result == null) {
                try {
                    val options = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    result = BitmapFactory.decodeFile(path, options)
                } catch (oom: OutOfMemoryError) {
                    sample *= 2
                }
                attempt++
            }
            val decoded = result ?: return null
            applyExifOrientation(path, decoded)
        } catch (t: Throwable) {
            null
        }
    }

    /** Gira o refleja el mapa de bits según la etiqueta EXIF de orientación. */
    private fun applyExifOrientation(path: String, bitmap: Bitmap): Bitmap {
        return try {
            val exif = ExifInterface(path)
            val orientation = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
            if (orientation == ExifInterface.ORIENTATION_NORMAL ||
                orientation == ExifInterface.ORIENTATION_UNDEFINED
            ) {
                return bitmap
            }
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.setRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.setRotate(-90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
                else -> return bitmap
            }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated != bitmap) bitmap.recycle()
            rotated
        } catch (oom: OutOfMemoryError) {
            bitmap
        } catch (t: Throwable) {
            bitmap
        }
    }
}
