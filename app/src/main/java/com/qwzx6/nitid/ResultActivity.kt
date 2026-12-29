package com.qwzx6.nitid

import android.graphics.Bitmap
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import com.qwzx6.nitid.databinding.ActivityResultBinding
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Muestra la última foto: la original y, si el procesado terminó bien, la mejorada.
 *
 * - Un solo [ZoomImageView] compartido entre «Antes» y «Después»: al cambiar de imagen se
 *   conservan el zoom y la posición exactos.
 * - Desglose de tiempos por paso del procesado en Rust.
 * - Si el procesado falló, se dice claramente y se indica que solo se guardó la original.
 */
class ResultActivity : AppCompatActivity() {

    private lateinit var binding: ActivityResultBinding
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var originalBitmap: Bitmap? = null
    private var improvedBitmap: Bitmap? = null
    private var showingAfter = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityResultBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsets()

        binding.backButton.setOnClickListener { finish() }
        binding.continueButton.setOnClickListener { finish() }

        binding.beforeButton.setOnClickListener { showImage(after = false) }
        binding.afterButton.setOnClickListener { showImage(after = true) }

        val prefs = Prefs(this)
        val path = prefs.lastPreviewPath
        val uri = prefs.lastUri
        val frames = prefs.lastFrames
        val totalMs = prefs.lastTotalMs

        if (path == null || uri == null) {
            binding.photoProgress.isVisible = false
            binding.photoPlaceholder.isVisible = true
            binding.photoView.isVisible = false
            binding.metaText.setText(R.string.result_no_photo)
            binding.toggleGroup.isVisible = false
            binding.zoomHint.isVisible = false
            binding.filesCard.isVisible = false
            binding.errorCard.isVisible = false
            binding.timingCard.isVisible = false
            return
        }

        // --- Datos que no dependen de decodificar las imágenes ---
        val seconds = String.format(Locale.getDefault(), "%.1f", totalMs / 1000.0)
        binding.metaText.text =
            resources.getQuantityString(R.plurals.result_meta, frames, frames, seconds)
        binding.originalFileText.text = prefs.lastDisplayPath.orEmpty()

        val processingOk = prefs.lastProcessingOk
        val processingFailed = prefs.lastProcessingFailed
        val improvedPath = if (processingOk) prefs.lastImprovedPreviewPath else null

        binding.filesCard.isVisible = true
        binding.improvedRow.isVisible = processingOk
        binding.improvedFileText.text = prefs.lastImprovedDisplayPath.orEmpty()

        if (processingFailed || (processingOk && improvedPath == null)) {
            binding.improvedRow.isVisible = false
            binding.toggleGroup.isVisible = false
            showError(
                if (processingFailed) {
                    prefs.lastProcessingError ?: getString(R.string.result_error_default)
                } else {
                    getString(R.string.result_error_improved_missing)
                }
            )
        } else if (processingOk) {
            populateTimings(prefs)
        }

        // --- Decodificar original y mejorada fuera del hilo principal ---
        ioExecutor.execute {
            val original = ImageDecode.decode(path, PREVIEW_MAX_DIMENSION)
            val improved = improvedPath?.let { ImageDecode.decode(it, PREVIEW_MAX_DIMENSION) }
            mainHandler.post {
                if (isDestroyed) return@post
                originalBitmap = original
                improvedBitmap = improved
                binding.photoProgress.isVisible = false

                if (original == null) {
                    binding.photoView.isVisible = false
                    binding.photoPlaceholder.isVisible = true
                    binding.toggleGroup.isVisible = false
                    binding.zoomHint.isVisible = false
                    binding.photoBadge.isVisible = false
                    return@post
                }

                binding.photoPlaceholder.isVisible = false
                binding.photoView.isVisible = true
                binding.zoomHint.isVisible = true

                if (processingOk) {
                    if (improved == null) {
                        // Se dijo que había mejorada pero no se puede abrir: nunca mostrarla como si fuera la original.
                        improvedBitmap = null
                        showError(getString(R.string.result_error_improved_missing))
                        binding.toggleGroup.isVisible = false
                        binding.improvedRow.isVisible = false
                        binding.photoBadge.isVisible = false
                        showImage(after = false)
                    } else {
                        binding.toggleGroup.isVisible = true
                        binding.photoBadge.isVisible = true
                        showImage(after = true)
                    }
                } else {
                    binding.toggleGroup.isVisible = false
                    binding.photoBadge.isVisible = false
                    showImage(after = false)
                }
            }
        }
    }

    /** Cambia entre la original y la mejorada sin tocar el zoom ni la posición. */
    private fun showImage(after: Boolean) {
        val bitmap = if (after) improvedBitmap else originalBitmap
        if (bitmap != null) {
            showingAfter = after
            binding.photoView.setImageBitmapKeepingView(bitmap)
            binding.beforeButton.isSelected = !after
            binding.afterButton.isSelected = after
            binding.photoBadge.setText(if (after) R.string.result_after else R.string.result_before)
        }
    }

    private fun showError(message: String) {
        binding.errorCard.isVisible = true
        binding.errorMessage.text = message
        binding.errorOriginalNote.isVisible = true
        binding.timingCard.isVisible = false
    }

    private fun populateTimings(prefs: Prefs) {
        val steps = prefs.lastProcessingSteps
        val processingMs = prefs.lastProcessingMs
        if (steps.isEmpty() && processingMs <= 0L) return

        binding.timingCard.isVisible = true
        binding.timingRows.removeAllViews()
        val density = resources.displayMetrics.density
        val vertical = (3 * density).toInt()

        for (step in steps) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            val name = TextView(this).apply {
                setText(stepLabel(step.key))
                setTextColor(getColor(R.color.text_secondary))
                textSize = 13f
                gravity = Gravity.START
                setPadding(0, vertical, 0, vertical)
            }
            val value = TextView(this).apply {
                text = formatMs(step.ms)
                setTextColor(getColor(R.color.text_primary))
                textSize = 13f
                gravity = Gravity.END
                setPadding((12 * density).toInt(), vertical, 0, vertical)
            }
            row.addView(name, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(value, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            binding.timingRows.addView(row)
        }

        binding.timingTotal.text = getString(R.string.result_timing_total, formatMs(processingMs.toDouble()))
        binding.timingTotal.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))

        val noiseBefore = prefs.lastNoiseBefore
        val noiseAfter = prefs.lastNoiseAfter
        if (noiseBefore > 0.0 && noiseAfter > 0.0) {
            binding.timingNoise.isVisible = true
            binding.timingNoise.text = getString(
                R.string.result_timing_noise,
                String.format(Locale.getDefault(), "%.2f", noiseBefore),
                String.format(Locale.getDefault(), "%.2f", noiseAfter)
            )
        } else {
            binding.timingNoise.isVisible = false
        }

        val aiBefore = prefs.lastAiMeanBefore
        val aiAfter = prefs.lastAiMeanAfter
        val aiDiff = prefs.lastAiMeanDiff
        if (aiBefore > 0.0 && aiAfter > 0.0) {
            binding.timingAi.isVisible = true
            binding.timingAi.text = getString(
                R.string.result_timing_ai,
                String.format(Locale.getDefault(), "%.1f", aiBefore),
                String.format(Locale.getDefault(), "%.1f", aiAfter),
                String.format(Locale.getDefault(), "%.1f", aiDiff)
            )
        } else {
            binding.timingAi.isVisible = false
        }
    }

    private fun stepLabel(key: String): String = when (key) {
        "decode_ref" -> getString(R.string.result_step_decode_ref)
        "align" -> getString(R.string.result_step_align)
        "average" -> getString(R.string.result_step_average)
        "white_balance" -> getString(R.string.result_step_white_balance)
        "local_contrast" -> getString(R.string.result_step_local_contrast)
        "sharpen" -> getString(R.string.result_step_sharpen)
        "encode" -> getString(R.string.result_step_encode)
        "ia" -> getString(R.string.result_step_ai)
        else -> key
    }

    private fun formatMs(ms: Double): String =
        if (ms >= 10.0) {
            String.format(Locale.getDefault(), "%.0f ms", ms)
        } else {
            String.format(Locale.getDefault(), "%.1f ms", ms)
        }

    override fun onDestroy() {
        super.onDestroy()
        ioExecutor.shutdown()
        mainHandler.removeCallbacksAndMessages(null)
    }

    private companion object {
        const val PREVIEW_MAX_DIMENSION = 1600
    }
}
