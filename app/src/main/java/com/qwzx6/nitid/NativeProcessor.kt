package com.qwzx6.nitid

import android.util.Log
import java.io.File

/**
 * Puente JNI con el procesado en Rust (`libnitid_core.so`, compilada con cargo-ndk para
 * arm64-v8a y armeabi-v7a).
 *
 * Rust devuelve siempre texto `clave=valor`; nunca lanza excepciones de negocio. Si la
 * librería nativa no está (por ejemplo, en una compilación sin Rust), se devuelve un error
 * explícito y la app muestra el fallo en lugar de fingir una mejora.
 */
object NativeProcessor {

    private const val LIBRARY = "nitid_core"

    private external fun nativeProcessBurst(frames: Array<String>, outputPath: String, options: String): String

    /** Un paso del procesado con su tiempo en milisegundos. */
    data class Step(val key: String, val ms: Double)

    data class Outcome(
        val ok: Boolean,
        val width: Int = 0,
        val height: Int = 0,
        val framesTotal: Int = 0,
        val framesUsed: Int = 0,
        val framesSkipped: Int = 0,
        val steps: List<Step> = emptyList(),
        val totalMs: Double = 0.0,
        val noiseBefore: Double = 0.0,
        val noiseAfter: Double = 0.0,
        val outputBytes: Long = 0L,
        val errorCode: String = "",
        val errorMessage: String = ""
    )

    /** Orden en el que se muestran los pasos. */
    val STEP_KEYS = listOf(
        "decode_ref",
        "align",
        "average",
        "white_balance",
        "local_contrast",
        "sharpen",
        "encode"
    )

    private const val MAP_DECODE_REF = "decode_ref_ms"
    private const val MAP_ALIGN = "align_ms"
    private const val MAP_AVERAGE = "average_ms"
    private const val MAP_WHITE_BALANCE = "white_balance_ms"
    private const val MAP_LOCAL_CONTRAST = "local_contrast_ms"
    private const val MAP_SHARPEN = "sharpen_ms"
    private const val MAP_ENCODE = "encode_ms"

    private val loaded: Boolean by lazy {
        try {
            System.loadLibrary(LIBRARY)
            true
        } catch (t: Throwable) {
            Log.e(LOG_TAG, "No se pudo cargar lib$LIBRARY.so; el procesado no está disponible", t)
            false
        }
    }

    val isAvailable: Boolean get() = loaded

    /**
     * Procesa la ráfaga: [frames].first() es la referencia (el fotograma más nítido).
     * Escribe la mejorada en [output] solo si todo el proceso termina bien.
     */
    fun processBurst(
        frames: List<File>,
        output: File,
        maxDim: Int,
        quality: Int = 92,
        zoom: Float = 1f
    ): Outcome {
        if (frames.isEmpty()) {
            return Outcome(ok = false, errorCode = "entrada", errorMessage = "La ráfaga está vacía.")
        }
        if (!loaded) {
            return Outcome(
                ok = false,
                errorCode = "libreria",
                errorMessage = "Esta compilación no incluye el procesado nativo."
            )
        }
        val text = try {
            nativeProcessBurst(
                frames.map { it.absolutePath }.toTypedArray(),
                output.absolutePath,
                "max_dim=$maxDim;quality=$quality;zoom=$zoom"
            )
        } catch (t: Throwable) {
            Log.e(LOG_TAG, "Fallo al llamar al procesado nativo", t)
            null
        }
        if (text.isNullOrBlank()) {
            return Outcome(
                ok = false,
                errorCode = "nativo",
                errorMessage = "El procesado nativo no devolvió ningún resultado."
            )
        }
        return parse(text)
    }

    private fun parse(text: String): Outcome {
        val values = HashMap<String, String>()
        for (line in text.lineSequence()) {
            val separator = line.indexOf('=')
            if (separator <= 0) continue
            values[line.substring(0, separator).trim()] = line.substring(separator + 1).trim()
        }

        if (values["status"] != "ok") {
            return Outcome(
                ok = false,
                errorCode = values["code"] ?: "desconocido",
                errorMessage = values["message"] ?: "Error desconocido del procesado."
            )
        }

        val keys = listOf(
            "decode_ref" to MAP_DECODE_REF,
            "align" to MAP_ALIGN,
            "average" to MAP_AVERAGE,
            "white_balance" to MAP_WHITE_BALANCE,
            "local_contrast" to MAP_LOCAL_CONTRAST,
            "sharpen" to MAP_SHARPEN,
            "encode" to MAP_ENCODE
        )
        val steps = keys.mapNotNull { (name, mapKey) ->
            values[mapKey]?.toDoubleOrNull()?.let { Step(name, it) }
        }

        val width = values["width"]?.toIntOrNull() ?: 0
        val height = values["height"]?.toIntOrNull() ?: 0
        val bytes = values["output_bytes"]?.toLongOrNull() ?: 0L
        if (width <= 0 || height <= 0 || bytes <= 0L) {
            return Outcome(
                ok = false,
                errorCode = "salida",
                errorMessage = "El procesado no generó una imagen válida."
            )
        }

        return Outcome(
            ok = true,
            width = width,
            height = height,
            framesTotal = values["frames_total"]?.toIntOrNull() ?: 0,
            framesUsed = values["frames_used"]?.toIntOrNull() ?: 0,
            framesSkipped = values["frames_skipped"]?.toIntOrNull() ?: 0,
            steps = steps,
            totalMs = values["total_ms"]?.toDoubleOrNull() ?: 0.0,
            noiseBefore = values["noise_before"]?.toDoubleOrNull() ?: 0.0,
            noiseAfter = values["noise_after"]?.toDoubleOrNull() ?: 0.0,
            outputBytes = bytes
        )
    }
}
