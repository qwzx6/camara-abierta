package com.qwzx6.nitid

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File

/**
 * Orquesta el procesado de la ráfaga en segundo plano y aplica el plan de respaldo por memoria:
 *
 * 1. Intenta con la resolución calculada por [DeviceProfile] y todos los fotogramas.
 * 2. Si Rust devuelve error de memoria, reduce la resolución de trabajo y reintenta.
 * 3. Si sigue faltando memoria, recorta la ráfaga (manteniendo siempre la referencia) y reintenta.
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
        val noiseAfter: Double = 0.0
    )

    private const val MAX_ATTEMPTS = 6
    private const val MIN_DIM = 512

    fun enhance(context: Context, frames: List<File>, output: File): Result {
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

        while (attempts < MAX_ATTEMPTS) {
            attempts++
            if (output.exists()) output.delete()

            val outcome = try {
                NativeProcessor.processBurst(active, output, maxDim)
            } catch (t: Throwable) {
                Log.e(LOG_TAG, "Excepción inesperada en el procesado nativo", t)
                if (output.exists()) output.delete()
                NativeProcessor.Outcome(
                    ok = false,
                    errorCode = "nativo",
                    errorMessage = "El procesado nativo falló de forma inesperada."
                )
            }
            lastSteps = outcome.steps
            val elapsed = SystemClock.elapsedRealtime() - started

            if (outcome.ok) {
                val valid = output.exists() && output.length() > 0L && outcome.outputBytes > 0L
                if (valid) {
                    Log.i(
                        LOG_TAG,
                        "mejora: ${outcome.width}x${outcome.height} fotogramas=${outcome.framesUsed}/${active.size} " +
                            "intentos=$attempts maxDim=$maxDim ruido=${"%.2f".format(outcome.noiseBefore)}->${"%.2f".format(outcome.noiseAfter)} " +
                            "pasos=" + outcome.steps.joinToString(",") { "${it.key}=${it.ms.toLong()}ms" } +
                            " total=${elapsed}ms"
                    )
                    return Result(
                        ok = true,
                        output = output,
                        steps = outcome.steps,
                        totalMs = elapsed,
                        errorMessage = null,
                        attempts = attempts,
                        maxDim = maxDim,
                        framesUsed = outcome.framesUsed,
                        framesTotal = active.size,
                        width = outcome.width,
                        height = outcome.height,
                        noiseBefore = outcome.noiseBefore,
                        noiseAfter = outcome.noiseAfter
                    )
                }
                errorCode = "salida"
                errorMessage = "El procesado no generó una imagen válida."
                if (output.exists()) output.delete()
                break
            }

            errorCode = outcome.errorCode
            errorMessage = outcome.errorMessage.ifBlank { "No se pudo mejorar la foto." }
            if (output.exists()) output.delete()
            Log.w(LOG_TAG, "procesado falló (intento $attempts, maxDim=$maxDim, fotogramas=${active.size}): [$errorCode] $errorMessage")

            if (errorCode != "memoria") break

            // Plan de respaldo por falta de memoria: primero resolución, después ráfaga.
            when {
                maxDim > MIN_DIM -> maxDim = maxOf(MIN_DIM, maxDim / 2)
                active.size > 2 -> active = active.take(maxOf(2, active.size / 2))
                else -> break
            }
        }

        if (output.exists()) output.delete()
        val userMessage = when (errorCode) {
            "memoria" -> "No hay memoria suficiente para mejorar la foto."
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
