package com.qwzx6.nitid

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Mejora local con IA (LiteRT + modelo Zero-DCE) sobre la salida del procesado en Rust.
 *
 * La red se ejecuta sobre una copia pequena de 512x512 para que quepa en telefonos de 2 GB.
 * Su resultado no sustituye a la foto: se calcula un mapa de cambio de tono (delta por canal),
 * se protege las altas luces y se aplica a resolucion completa sobre la imagen de Rust, que
 * conserva todo el detalle. La fuerza se adapta a la luminosidad media: en fotos oscuras se
 * aplica entera y en fotos claras se mezcla de forma moderada.
 *
 * Si el modelo falta, LiteRT falla o no hay memoria, devuelve `ok = false` con un error
 * explicito y nunca deja un archivo de salida a medias.
 */
object AiEnhancer {

    data class Result(
        val ok: Boolean,
        val output: File?,
        val errorCode: String = "",
        val errorMessage: String? = null,
        val totalMs: Long = 0L,
        val inferenceMs: Long = 0L,
        val meanBefore: Double = 0.0,
        val meanAfter: Double = 0.0,
        val meanDiff: Double = 0.0,
        val blendWeight: Double = 0.0,
        val width: Int = 0,
        val height: Int = 0
    )

    private const val TAG = "NitidIA"
    private const val ASSET_PATH = "models/zerodce_512.tflite"
    private const val MODEL_SIZE = 512
    private const val MODEL_BYTES = 336156L
    private const val AI_MAX_DIM = 2560
    private const val MIN_DIM = 512
    private const val OUTPUT_QUALITY = 94

    fun enhance(context: Context, input: File, output: File, maxDimension: Int): Result {
        val started = SystemClock.elapsedRealtime()
        if (!input.exists() || input.length() <= 0L) {
            if (output.exists()) output.delete()
            return Result(
                ok = false,
                output = null,
                errorCode = "entrada",
                errorMessage = "No hay imagen procesada para aplicar la IA.",
                totalMs = SystemClock.elapsedRealtime() - started
            )
        }

        if (output.exists()) output.delete()
        var dim = maxDimension.coerceIn(MIN_DIM, AI_MAX_DIM)
        var attempt = 0
        while (attempt < 3) {
            attempt++
            try {
                val result = enhanceOnce(context, input, output, dim, started)
                if (result.ok || result.errorCode != "memoria") return result
            } catch (oom: OutOfMemoryError) {
                Log.w(TAG, "Sin memoria con lado mayor $dim (intento $attempt)")
                if (output.exists()) output.delete()
                if (dim <= MIN_DIM) {
                    return Result(
                        ok = false,
                        output = null,
                        errorCode = "memoria",
                        errorMessage = "No hay memoria suficiente para aplicar la IA.",
                        totalMs = SystemClock.elapsedRealtime() - started
                    )
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Fallo de la IA local", t)
                if (output.exists()) output.delete()
                return Result(
                    ok = false,
                    output = null,
                    errorCode = "ia",
                    errorMessage = "La IA local fallo de forma inesperada.",
                    totalMs = SystemClock.elapsedRealtime() - started
                )
            }
            dim = max(MIN_DIM, dim / 2)
        }
        if (output.exists()) output.delete()
        return Result(
            ok = false,
            output = null,
            errorCode = "memoria",
            errorMessage = "No hay memoria suficiente para aplicar la IA.",
            totalMs = SystemClock.elapsedRealtime() - started
        )
    }

    private fun enhanceOnce(
        context: Context,
        input: File,
        output: File,
        maxDimension: Int,
        started: Long
    ): Result {
        val modelFile = ensureModelFile(context)
            ?: return Result(
                ok = false,
                output = null,
                errorCode = "modelo",
                errorMessage = "El modelo de IA local no esta disponible en esta instalacion.",
                totalMs = SystemClock.elapsedRealtime() - started
            )

        val src = ImageDecode.decodeBounded(input.absolutePath, maxDimension)
            ?: return Result(
                ok = false,
                output = null,
                errorCode = "ia",
                errorMessage = "No se pudo leer la imagen para aplicar la IA.",
                totalMs = SystemClock.elapsedRealtime() - started
            )

        var small: Bitmap? = null
        var deltaSmall: Bitmap? = null
        var deltaScaled: Bitmap? = null
        var outBitmap: Bitmap? = null
        var interpreter: Interpreter? = null
        try {
            val w = src.width
            val h = src.height
            if (w < 16 || h < 16) {
                return Result(
                    ok = false,
                    output = null,
                    errorCode = "ia",
                    errorMessage = "La imagen es demasiado pequena para la IA.",
                    totalMs = SystemClock.elapsedRealtime() - started
                )
            }

            small = Bitmap.createScaledBitmap(src, MODEL_SIZE, MODEL_SIZE, true)
            val smallPixels = IntArray(MODEL_SIZE * MODEL_SIZE)
            small.getPixels(smallPixels, 0, MODEL_SIZE, 0, 0, MODEL_SIZE, MODEL_SIZE)

            var lumaSum = 0.0
            for (p in smallPixels) {
                val r = ((p shr 16) and 0xff) / 255f
                val g = ((p shr 8) and 0xff) / 255f
                val b = (p and 0xff) / 255f
                lumaSum += 0.2126 * r + 0.7152 * g + 0.0722 * b
            }
            val meanLuma = lumaSum / smallPixels.size * 255.0
            val blendWeight = when {
                meanLuma <= 85.0 -> 1.0
                meanLuma <= 165.0 -> 1.0 - (meanLuma - 85.0) / 80.0 * 0.45
                else -> (0.55 - (meanLuma - 165.0) / 90.0 * 0.25).coerceAtLeast(0.30)
            }.toFloat()

            val modelBuffer = FileInputStream(modelFile).channel.use { channel ->
                channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size())
            }
            val threads = max(1, Runtime.getRuntime().availableProcessors() - 1).coerceAtMost(2)
            interpreter = Interpreter(
                modelBuffer,
                Interpreter.Options().setNumThreads(threads)
            )
            val inShape = interpreter.getInputTensor(0).shape()
            val outShape = interpreter.getOutputTensor(0).shape()
            val expected = intArrayOf(1, MODEL_SIZE, MODEL_SIZE, 3)
            if (!inShape.contentEquals(expected) || !outShape.contentEquals(expected)) {
                return Result(
                    ok = false,
                    output = null,
                    errorCode = "modelo",
                    errorMessage = "El modelo de IA local no tiene el formato esperado.",
                    totalMs = SystemClock.elapsedRealtime() - started
                )
            }

            val elementCount = MODEL_SIZE * MODEL_SIZE * 3
            val inputBuffer = ByteBuffer.allocateDirect(elementCount * 4)
                .order(ByteOrder.nativeOrder())
            for (p in smallPixels) {
                inputBuffer.putFloat(((p shr 16) and 0xff) / 255f)
                inputBuffer.putFloat(((p shr 8) and 0xff) / 255f)
                inputBuffer.putFloat((p and 0xff) / 255f)
            }
            inputBuffer.rewind()
            val outputBuffer = ByteBuffer.allocateDirect(elementCount * 4)
                .order(ByteOrder.nativeOrder())

            val inferStart = SystemClock.elapsedRealtime()
            interpreter.run(inputBuffer, outputBuffer)
            val inferenceMs = SystemClock.elapsedRealtime() - inferStart
            outputBuffer.rewind()

            // Mapa de cambio de tono en 512x512: objetivo = original + w * (IA - original).
            val deltaPixels = IntArray(smallPixels.size)
            for (i in smallPixels.indices) {
                val p = smallPixels[i]
                val or = ((p shr 16) and 0xff) / 255f
                val og = ((p shr 8) and 0xff) / 255f
                val ob = (p and 0xff) / 255f
                val aiR = outputBuffer.getFloat().coerceIn(0f, 1f)
                val aiG = outputBuffer.getFloat().coerceIn(0f, 1f)
                val aiB = outputBuffer.getFloat().coerceIn(0f, 1f)

                val luma = 0.2126f * or + 0.7152f * og + 0.0722f * ob
                val highlight = smoothstep(0.72f, 0.98f, luma)
                val localWeight = blendWeight * (1f - 0.65f * highlight)

                val dr = (localWeight * (aiR - or)).coerceIn(-1f, 1f)
                val dg = (localWeight * (aiG - og)).coerceIn(-1f, 1f)
                val db = (localWeight * (aiB - ob)).coerceIn(-1f, 1f)
                val er = ((dr * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255)
                val eg = ((dg * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255)
                val eb = ((db * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255)
                deltaPixels[i] = Color.argb(255, er, eg, eb)
            }

            deltaSmall = Bitmap.createBitmap(deltaPixels, MODEL_SIZE, MODEL_SIZE, Bitmap.Config.ARGB_8888)
            deltaScaled = Bitmap.createScaledBitmap(deltaSmall, w, h, true)
            val srcPixels = IntArray(w * h)
            val deltaPixelsBig = IntArray(w * h)
            src.getPixels(srcPixels, 0, w, 0, 0, w, h)
            deltaScaled.getPixels(deltaPixelsBig, 0, w, 0, 0, w, h)

            val outPixels = IntArray(w * h)
            var sumBefore = 0.0
            var sumAfter = 0.0
            var sumAbs = 0.0
            for (i in srcPixels.indices) {
                val sp = srcPixels[i]
                val dp = deltaPixelsBig[i]
                val r = (sp shr 16) and 0xff
                val g = (sp shr 8) and 0xff
                val b = sp and 0xff

                val dr = (((dp shr 16) and 0xff) - 127.5f) * 2.0f
                val dg = (((dp shr 8) and 0xff) - 127.5f) * 2.0f
                val db = ((dp and 0xff) - 127.5f) * 2.0f
                val nr = (r + dr).coerceIn(0f, 255f).roundToInt()
                val ng = (g + dg).coerceIn(0f, 255f).roundToInt()
                val nb = (b + db).coerceIn(0f, 255f).roundToInt()
                outPixels[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb

                sumBefore += 0.2126 * r + 0.7152 * g + 0.0722 * b
                sumAfter += 0.2126 * nr + 0.7152 * ng + 0.0722 * nb
                sumAbs += (abs(nr - r) + abs(ng - g) + abs(nb - b)) / 3.0
            }
            val count = outPixels.size.coerceAtLeast(1)
            val meanBefore = sumBefore / count
            val meanAfter = sumAfter / count
            val meanDiff = sumAbs / count

            outBitmap = Bitmap.createBitmap(outPixels, w, h, Bitmap.Config.ARGB_8888)
            output.parentFile?.let { if (!it.exists()) it.mkdirs() }
            val partial = File(output.parentFile, output.name + ".parcial")
            if (partial.exists()) partial.delete()
            var encoded = false
            FileOutputStream(partial).use { out ->
                encoded = outBitmap.compress(Bitmap.CompressFormat.JPEG, OUTPUT_QUALITY, out)
            }
            if (!encoded || !partial.exists() || partial.length() <= 0L) {
                if (partial.exists()) partial.delete()
                return Result(
                    ok = false,
                    output = null,
                    errorCode = "ia",
                    errorMessage = "No se pudo guardar la foto mejorada con IA.",
                    totalMs = SystemClock.elapsedRealtime() - started
                )
            }
            if (output.exists()) output.delete()
            if (!partial.renameTo(output)) {
                partial.copyTo(output, overwrite = true)
                partial.delete()
            }
            val totalMs = SystemClock.elapsedRealtime() - started
            Log.i(
                TAG,
                "IA: ${w}x${h} peso=${"%.2f".format(java.util.Locale.US, blendWeight)} " +
                    "luma=${"%.1f".format(java.util.Locale.US, meanBefore)}->${"%.1f".format(java.util.Locale.US, meanAfter)} " +
                    "cambio=${"%.1f".format(java.util.Locale.US, meanDiff)} inferencia=${inferenceMs}ms total=${totalMs}ms"
            )
            return Result(
                ok = true,
                output = output,
                totalMs = totalMs,
                inferenceMs = inferenceMs,
                meanBefore = meanBefore,
                meanAfter = meanAfter,
                meanDiff = meanDiff,
                blendWeight = blendWeight.toDouble(),
                width = w,
                height = h
            )
        } finally {
            interpreter?.close()
            if (outBitmap != null && !outBitmap.isRecycled) outBitmap.recycle()
            if (deltaScaled != null && deltaScaled !== deltaSmall && !deltaScaled.isRecycled) {
                deltaScaled.recycle()
            }
            if (deltaSmall != null && !deltaSmall.isRecycled) deltaSmall.recycle()
            if (small != null && !small.isRecycled) small.recycle()
            if (!src.isRecycled) src.recycle()
        }
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Copia el modelo desde assets a cache una sola vez y comprueba su tamano. */
    private fun ensureModelFile(context: Context): File? {
        return try {
            val model = File(context.cacheDir, "zerodce_512.tflite")
            if (model.exists() && model.length() == MODEL_BYTES) return model
            if (model.exists()) model.delete()
            val partial = File(context.cacheDir, "zerodce_512.tflite.parcial")
            context.assets.open(ASSET_PATH).use { input ->
                FileOutputStream(partial).use { out -> input.copyTo(out) }
            }
            if (partial.length() != MODEL_BYTES) {
                partial.delete()
                Log.e(TAG, "El modelo de IA del APK no tiene el tamano esperado")
                return null
            }
            if (!partial.renameTo(model)) {
                partial.copyTo(model, overwrite = true)
                partial.delete()
            }
            model
        } catch (t: Throwable) {
            Log.e(TAG, "No se pudo preparar el modelo de IA", t)
            null
        }
    }
}
