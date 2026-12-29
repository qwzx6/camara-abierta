package com.qwzx6.nitid

import android.content.Context

/**
 * Preferencias locales. Nada de esto sale del teléfono.
 *
 * Guarda el resultado de la última foto: la original, la mejorada (si se pudo crear) y el
 * desglose de tiempos del procesado. La mejorada solo se marca como válida cuando existe un
 * archivo distinto de la original; si el procesado falló, se guarda el error y ninguna ruta
 * de mejorada.
 */
class Prefs(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** Si es true, la bienvenida se muestra al arrancar la app. */
    var showWelcomeOnStart: Boolean
        get() = sp.getBoolean(KEY_SHOW_WELCOME, true)
        set(value) {
            sp.edit().putBoolean(KEY_SHOW_WELCOME, value).apply()
        }

    fun saveLastResult(
        uri: String,
        previewPath: String,
        displayPath: String,
        frames: Int,
        totalMs: Long,
        improvedUri: String?,
        improvedPreviewPath: String?,
        improvedDisplayPath: String?,
        processingStatus: String?,
        processingError: String?,
        steps: List<NativeProcessor.Step>,
        processingMs: Long,
        processingAttempts: Int,
        noiseBefore: Double,
        noiseAfter: Double,
        aiMeanBefore: Double = 0.0,
        aiMeanAfter: Double = 0.0,
        aiMeanDiff: Double = 0.0,
        aiBlendWeight: Double = 0.0
    ) {
        val stepsText = steps.joinToString(";") { "${it.key}=${it.ms}" }
        sp.edit()
            .putString(KEY_LAST_URI, uri)
            .putString(KEY_LAST_PREVIEW, previewPath)
            .putString(KEY_LAST_DISPLAY, displayPath)
            .putInt(KEY_LAST_FRAMES, frames)
            .putLong(KEY_LAST_MS, totalMs)
            .putString(KEY_IMPROVED_URI, improvedUri)
            .putString(KEY_IMPROVED_PREVIEW, improvedPreviewPath)
            .putString(KEY_IMPROVED_DISPLAY, improvedDisplayPath)
            .putString(KEY_PROCESSING_STATUS, processingStatus)
            .putString(KEY_PROCESSING_ERROR, processingError)
            .putString(KEY_PROCESSING_STEPS, stepsText)
            .putLong(KEY_PROCESSING_MS, processingMs)
            .putInt(KEY_PROCESSING_ATTEMPTS, processingAttempts)
            .putFloat(KEY_NOISE_BEFORE, noiseBefore.toFloat())
            .putFloat(KEY_NOISE_AFTER, noiseAfter.toFloat())
            .putFloat(KEY_AI_MEAN_BEFORE, aiMeanBefore.toFloat())
            .putFloat(KEY_AI_MEAN_AFTER, aiMeanAfter.toFloat())
            .putFloat(KEY_AI_MEAN_DIFF, aiMeanDiff.toFloat())
            .putFloat(KEY_AI_BLEND_WEIGHT, aiBlendWeight.toFloat())
            .apply()
    }

    val lastUri: String? get() = sp.getString(KEY_LAST_URI, null)
    val lastPreviewPath: String? get() = sp.getString(KEY_LAST_PREVIEW, null)
    val lastDisplayPath: String? get() = sp.getString(KEY_LAST_DISPLAY, null)
    val lastFrames: Int get() = sp.getInt(KEY_LAST_FRAMES, 0)
    val lastTotalMs: Long get() = sp.getLong(KEY_LAST_MS, 0L)

    val lastImprovedUri: String? get() = sp.getString(KEY_IMPROVED_URI, null)
    val lastImprovedPreviewPath: String? get() = sp.getString(KEY_IMPROVED_PREVIEW, null)
    val lastImprovedDisplayPath: String? get() = sp.getString(KEY_IMPROVED_DISPLAY, null)

    /** "ok" si la última foto tiene mejorada, "error" si el procesado falló, null si es un resultado antiguo. */
    val lastProcessingStatus: String? get() = sp.getString(KEY_PROCESSING_STATUS, null)
    val lastProcessingError: String? get() = sp.getString(KEY_PROCESSING_ERROR, null)
    val lastProcessingMs: Long get() = sp.getLong(KEY_PROCESSING_MS, 0L)
    val lastProcessingAttempts: Int get() = sp.getInt(KEY_PROCESSING_ATTEMPTS, 0)
    val lastNoiseBefore: Double get() = sp.getFloat(KEY_NOISE_BEFORE, 0f).toDouble()
    val lastNoiseAfter: Double get() = sp.getFloat(KEY_NOISE_AFTER, 0f).toDouble()
    val lastAiMeanBefore: Double get() = sp.getFloat(KEY_AI_MEAN_BEFORE, 0f).toDouble()
    val lastAiMeanAfter: Double get() = sp.getFloat(KEY_AI_MEAN_AFTER, 0f).toDouble()
    val lastAiMeanDiff: Double get() = sp.getFloat(KEY_AI_MEAN_DIFF, 0f).toDouble()
    val lastAiBlendWeight: Double get() = sp.getFloat(KEY_AI_BLEND_WEIGHT, 0f).toDouble()

    val lastProcessingOk: Boolean
        get() = lastProcessingStatus == STATUS_OK && !lastImprovedUri.isNullOrEmpty() &&
            !lastImprovedPreviewPath.isNullOrEmpty()

    val lastProcessingFailed: Boolean
        get() = lastProcessingStatus == STATUS_ERROR

    val lastProcessingSteps: List<NativeProcessor.Step>
        get() {
            val raw = sp.getString(KEY_PROCESSING_STEPS, null) ?: return emptyList()
            return raw.split(';').mapNotNull { part ->
                val i = part.indexOf('=')
                if (i <= 0) return@mapNotNull null
                val key = part.substring(0, i)
                val ms = part.substring(i + 1).toDoubleOrNull() ?: return@mapNotNull null
                NativeProcessor.Step(key, ms)
            }
        }

    companion object {
        const val STATUS_OK = "ok"
        const val STATUS_ERROR = "error"

        private const val NAME = "nitid"
        private const val KEY_SHOW_WELCOME = "show_welcome_on_start"
        private const val KEY_LAST_URI = "last_uri"
        private const val KEY_LAST_PREVIEW = "last_preview_path"
        private const val KEY_LAST_DISPLAY = "last_display_path"
        private const val KEY_LAST_FRAMES = "last_frames"
        private const val KEY_LAST_MS = "last_total_ms"
        private const val KEY_IMPROVED_URI = "last_improved_uri"
        private const val KEY_IMPROVED_PREVIEW = "last_improved_preview"
        private const val KEY_IMPROVED_DISPLAY = "last_improved_display"
        private const val KEY_PROCESSING_STATUS = "last_processing_status"
        private const val KEY_PROCESSING_ERROR = "last_processing_error"
        private const val KEY_PROCESSING_STEPS = "last_processing_steps"
        private const val KEY_PROCESSING_MS = "last_processing_ms"
        private const val KEY_PROCESSING_ATTEMPTS = "last_processing_attempts"
        private const val KEY_NOISE_BEFORE = "last_noise_before"
        private const val KEY_NOISE_AFTER = "last_noise_after"
        private const val KEY_AI_MEAN_BEFORE = "last_ai_mean_before"
        private const val KEY_AI_MEAN_AFTER = "last_ai_mean_after"
        private const val KEY_AI_MEAN_DIFF = "last_ai_mean_diff"
        private const val KEY_AI_BLEND_WEIGHT = "last_ai_blend_weight"
    }
}
