package com.qwzx6.nitid

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import com.qwzx6.nitid.databinding.ActivityResultBinding
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Muestra la última foto guardada con zoom táctil (pellizcar, arrastrar y doble toque).
 */
class ResultActivity : AppCompatActivity() {

    private lateinit var binding: ActivityResultBinding
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityResultBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsets()

        binding.backButton.setOnClickListener { finish() }
        binding.continueButton.setOnClickListener { finish() }

        val prefs = Prefs(this)
        val path = prefs.lastPreviewPath
        val uri = prefs.lastUri
        val frames = prefs.lastFrames
        val totalMs = prefs.lastTotalMs

        if (path == null || uri == null) {
            binding.photoProgress.isVisible = false
            binding.photoPlaceholder.isVisible = true
            binding.zoomHint.isVisible = false
            binding.savedText.setText(R.string.result_no_photo)
            binding.fileNameText.isVisible = false
            binding.metaText.isVisible = false
            return
        }

        binding.fileNameText.text = prefs.lastDisplayPath.orEmpty()
        val seconds = String.format(Locale.getDefault(), "%.1f", totalMs / 1000.0)
        binding.metaText.text =
            resources.getQuantityString(R.plurals.result_meta, frames, frames, seconds)

        ioExecutor.execute {
            val bitmap = ImageDecode.decode(path, 1600)
            mainHandler.post {
                if (isDestroyed) return@post
                binding.photoProgress.isVisible = false
                if (bitmap != null) {
                    binding.photoView.setImageBitmap(bitmap)
                    binding.photoView.isVisible = true
                    binding.photoView.resetZoom()
                    binding.photoPlaceholder.isVisible = false
                    binding.zoomHint.isVisible = true
                } else {
                    binding.photoView.isVisible = false
                    binding.photoPlaceholder.isVisible = true
                    binding.zoomHint.isVisible = false
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ioExecutor.shutdown()
        mainHandler.removeCallbacksAndMessages(null)
    }
}
