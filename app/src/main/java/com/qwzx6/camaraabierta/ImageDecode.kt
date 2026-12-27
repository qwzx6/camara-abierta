package com.qwzx6.camaraabierta

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlin.math.max

/**
 * Decodifica JPEG reduciendo la resolución para no cargar 12 MP completos en memoria.
 * Si falta memoria, reintenta con más reducción; nunca lanza OutOfMemoryError.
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
            result
        } catch (t: Throwable) {
            null
        }
    }
}
