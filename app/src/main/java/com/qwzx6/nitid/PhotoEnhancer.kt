package com.qwzx6.nitid

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * Orquesta el procesado de la ráfaga en segundo plano:
 *
 * 1. Rust alinea, promedia, ajusta color/contraste/nitidez y codifica una imagen intermedia.
 * 2. La IA local (LiteRT + Zero-DCE) corrige la iluminación de forma adaptativa sobre esa
 *    imagen y escribe la mejorada final.
 * 3. Si falta memoria, reduce la resolución de trabajo y reintenta; si sigue faltando,
 *    recorta la ráfaga manteniendo siempre la referencia.
 *
 * Nunca devuelve éxito si no existe un archivo de salida válido y distinto de la entrada:
 * si algo falla, borra cualquier resto y devuelve `ok = false` con un mensaje para la interfaz.
 */
object PhotoEnhancer {

    data class Result(
        val ok: Boolean,
        val output: File?,
        val steps: List<NativeProcessor.Step>,
        val totalMs: Long,
        val errorMessage: String?,
        val attempts: Int,
        val maxDim: Int,
        val framesUsed: Int = 0,
        val framesTotal: Int = 0,
        val width: Int = 0,
        val height: Int = 0,
        val noiseBefore: Double = 0.0,
        val noiseAfter: Double = 0.0,
        val aiMeanBefore: Double = 0.0,
        val aiMeanAfter: Double = 0.0,
        val aiMeanDiff: Double = 0.0,
        val aiBlendWeight: Double = 0.0
    )

    private const val MAX_ATTEMPTS = 6
    private const val MIN_DIM = 512

    fun enhance(
        context: Context,
        frames: List<File>,
        output: File,
        zoom: Float = 1f
    ): Result {
        val started = SystemClock.elapsedRealtime()
        if (frames.isEmpty()) {
            return Result(
                ok = false, output = null, steps = emptyList(), totalMs = 0L,
                errorMessage = "La ráfaga está vacía.", attempts = 0, maxDim = 0
            )
        }

        var maxDim = DeviceProfile.processingMaxDimension(context)
        var active = frames.toList()
        var attempts = 0
        var lastSteps: List<NativeProcessor.Step> = emptyList()
        var errorCode = ""
        var errorMessage = "No se pudo mejorar la foto."
        val rustOutput = File(output.parentFile, output.nameWithoutExtension + "_rust.jpg")

        while (attempts < MAX_ATTEMPTS) {
            attempts++
            if (output.exists()) output.delete()
            if (rustOutput.exists()) rustOutput.delete()

            val outcome = try {
                NativeProcessor.processBurst(active, rustOutput, maxDim, 92, zoom)
            } catch (t: Throwable) {
                Log.e(LOG_TAG, "Excepción inesperada en el procesado nativo", t)
                if (rustOutput.exists()) rustOutput.delete()
                NativeProcessor.Outcome(
                    ok = false,
                    errorCode = "nativo",
                    errorMessage = "El procesado nativo falló de forma inesperada."
                )
            }
            lastSteps = outcome.steps

            if (outcome.ok) {
                val rustValid = rustOutput.exists() && rustOutput.length() > 0L && outcome.outputBytes > 0L
                if (!rustValid) {
                    errorCode = "salida"
                    errorMessage = "El procesado no generó una imagen válida."
                    if (rustOutput.exists()) rustOutput.delete()
                    if (output.exists()) output.delete()
                    break
                }

                val ai = try {
                    AiEnhancer.enhance(context, rustOutput, output, maxDim)
                } catch (t: Throwable) {
                    Log.e(LOG_TAG, "Excepción inesperada en la IA local", t)
                    if (output.exists()) output.delete()
                    AiEnhancer.Result(
                        ok = false,
                        output = null,
                        errorCode = "ia",
                        errorMessage = "La IA local falló de forma inesperada."
                    )
                }
                if (rustOutput.exists()) rustOutput.delete()

                if (ai.ok) {
                    val valid = output.exists() && output.length() > 0L
                    if (valid) {
                        val steps = outcome.steps + NativeProcessor.Step("ia", ai.totalMs.toDouble())
                        val elapsed = SystemClock.elapsedRealtime() - started
                        Log.i(
                            LOG_TAG,
                            "mejora: ${ai.width}x${ai.height} fotogramas=${outcome.framesUsed}/${active.size} " +
                                "intentos=$attempts maxDim=$maxDim zoom=${"%.2f".format(Locale.US, zoom)} " +
                                "ruido=${"%.2f".format(Locale.US, outcome.noiseBefore)}->${"%.2f".format(Locale.US, outcome.noiseAfter)} " +
                                "ia_luma=${"%.1f".format(Locale.US, ai.meanBefore)}->${"%.1f".format(Locale.US, ai.meanAfter)} " +
                                "ia_cambio=${"%.1f".format(Locale.US, ai.meanDiff)} ia_peso=${"%.2f".format(Locale.US, ai.blendWeight)} " +
                                "pasos=" + steps.joinToString(",") { "${it.key}=${it.ms.toLong()}ms" } +
                                " total=${elapsed}ms"
                        )
                        return Result(
                            ok = true,
                            output = output,
                            steps = steps,
                            totalMs = elapsed,
                            errorMessage = null,
                            attempts = attempts,
                            maxDim = maxDim,
                            framesUsed = outcome.framesUsed,
                            framesTotal = active.size,
                            width = ai.width,
                            height = ai.height,
                            noiseBefore = outcome.noiseBefore,
                            noiseAfter = outcome.noiseAfter,
                            aiMeanBefore = ai.meanBefore,
                            aiMeanAfter = ai.meanAfter,
                            aiMeanDiff = ai.meanDiff,
                            aiBlendWeight = ai.blendWeight
                        )
                    }
                    errorCode = "salida"
                    errorMessage = "La IA local no generó una imagen válida."
                    if (output.exists()) output.delete()
                    break
                }

                errorCode = ai.errorCode.ifBlank { "ia" }
                errorMessage = ai.errorMessage ?: "No se pudo aplicar la mejora con IA."
                if (output.exists()) output.delete()
                Log.w(
                    LOG_TAG,
                    "IA falló (intento $attempts, maxDim=$maxDim): [$errorCode] $errorMessage"
                )
                if (errorCode != "memoria") break
            } else {
                errorCode = outcome.errorCode
                errorMessage = outcome.errorMessage.ifBlank { "No se pudo mejorar la foto." }
                if (rustOutput.exists()) rustOutput.delete()
                if (output.exists()) output.delete()
                Log.w(
                    LOG_TAG,
                    "procesado falló (intento $attempts, maxDim=$maxDim, fotogramas=${active.size}): [$errorCode] $errorMessage"
                )
                if (errorCode != "memoria") break
            }

            // Plan de respaldo por falta de memoria: primero resolución, después ráfaga.
            when {
                maxDim > MIN_DIM -> maxDim = maxOf(MIN_DIM, maxDim / 2)
                active.size > 2 -> active = active.take(maxOf(2, active.size / 2))
                else -> break
            }
        }

        if (rustOutput.exists()) rustOutput.delete()
        if (output.exists()) output.delete()
        val userMessage = when (errorCode) {
            "memoria" -> "No hay memoria suficiente para mejorar la foto."
            "modelo" -> "El modelo de IA local no está disponible en esta instalación."
            "ia" -> "La IA local no pudo aplicarse a la foto."
            "libreria", "nativo", "jni" -> "El procesado nativo no está disponible en esta instalación."
            else -> "No se pudo mejorar la foto."
        }
        Log.e(LOG_TAG, "mejora fallida tras $attempts intento(s): [$errorCode] $errorMessage")
        return Result(
            ok = false,
            output = null,
            steps = lastSteps,
            totalMs = SystemClock.elapsedRealtime() - started,
            errorMessage = userMessage,
            attempts = attempts,
            maxDim = maxDim
        )
    }
}
