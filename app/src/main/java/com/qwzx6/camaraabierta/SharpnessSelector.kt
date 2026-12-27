package com.qwzx6.camaraabierta

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/**
 * Elige el fotograma más nítido de la ráfaga (varianza del laplaciano sobre una copia pequeña).
 * Es solo una selección barata para la fase 1; la alineación y el promedio reales llegan con Rust.
 */
object SharpnessSelector {

    private const val TARGET = 512

    fun pickSharpest(files: List<File>): File {
        if (files.size <= 1) return files.first()
        var best = files.first()
        var bestScore = Double.NEGATIVE_INFINITY
        for (file in files) {
            val score = try {
                score(file)
            } catch (t: Throwable) {
                Double.NEGATIVE_INFINITY
            }
            if (score > bestScore) {
                bestScore = score
                best = file
            }
        }
        return best
    }

    private fun score(file: File): Double {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return Double.NEGATIVE_INFINITY

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= TARGET && bounds.outHeight / (sample * 2) >= TARGET) sample *= 2

        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bitmap = BitmapFactory.decodeFile(file.absolutePath, options) ?: return Double.NEGATIVE_INFINITY
        try {
            val w = bitmap.width
            val h = bitmap.height
            if (w < 3 || h < 3) return Double.NEGATIVE_INFINITY

            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            val luma = IntArray(w * h) { i ->
                val p = pixels[i]
                (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
            }

            var sum = 0.0
            var sumSq = 0.0
            var count = 0
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val i = row + x
                    val lap = (4 * luma[i] - luma[i - 1] - luma[i + 1] - luma[i - w] - luma[i + w]).toDouble()
                    sum += lap
                    sumSq += lap * lap
                    count++
                }
            }
            if (count == 0) return Double.NEGATIVE_INFINITY
            val mean = sum / count
            return sumSq / count - mean * mean
        } finally {
            bitmap.recycle()
        }
    }
}
