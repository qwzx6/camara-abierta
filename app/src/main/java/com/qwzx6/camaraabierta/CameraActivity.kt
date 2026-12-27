package com.qwzx6.camaraabierta

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import com.qwzx6.camaraabierta.databinding.ActivityCameraBinding
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Pantalla de cámara: vista previa CameraX, botón de disparo y ráfaga en segundo plano.
 *
 * La ráfaga se captura en un hilo propio (nunca en el hilo de la interfaz) y la vista previa
 * sigue activa mientras tanto. La fase 1 guarda el fotograma más nítido como original;
 * las fases 2 y 3 añadirán el procesado en Rust y la mejora con IA.
 */
class CameraActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCameraBinding
    private val prefs by lazy { Prefs(this) }

    /** Un solo hilo para capturar y guardar: la interfaz nunca se bloquea. */
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var cameraProvider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var flashOn = false
    private var capturing = false
    private var cameraStarting = false
    private var permissionRequested = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            permissionRequested = true
            if (hasPermissions()) {
                showCameraUi()
                startCameraIfNeeded()
            } else {
                showPermissionPanel()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityCameraBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.topBar.applySystemBarInsets(top = true, bottom = false)
        binding.bottomBar.applySystemBarInsets(top = false, bottom = true)

        binding.shutterButton.setOnClickListener { startBurst() }
        binding.switchCameraButton.setOnClickListener { toggleCamera() }
        binding.flashButton.setOnClickListener { toggleFlash() }
        binding.settingsButton.setOnClickListener {
            if (!capturing) {
                startActivity(Intent(this, SettingsActivity::class.java))
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
            }
        }
        binding.thumbnailButton.setOnClickListener {
            if (!capturing && prefs.lastUri != null) {
                startActivity(Intent(this, ResultActivity::class.java))
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
            }
        }
        binding.permissionButton.setOnClickListener { permissionLauncher.launch(requiredPermissions()) }

        updateFlashUi()
        restoreThumbnail()

        if (hasPermissions()) {
            showCameraUi()
        } else {
            showPermissionPanel()
            if (!permissionRequested) {
                permissionRequested = true
                permissionLauncher.launch(requiredPermissions())
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (hasPermissions()) {
            showCameraUi()
            startCameraIfNeeded()
        } else {
            // Por si el permiso se revocó desde Ajustes mientras la app estaba en segundo plano.
            showPermissionPanel()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        ioExecutor.shutdown()
        mainHandler.removeCallbacksAndMessages(null)
    }

    // ---------------------------------------------------------------- permisos

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return list.toTypedArray()
    }

    private fun hasPermissions(): Boolean = requiredPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun showCameraUi() {
        binding.permissionPanel.isVisible = false
        binding.cameraUi.isVisible = true
    }

    private fun showPermissionPanel() {
        resetCaptureState()
        imageCapture = null
        runCatching { cameraProvider?.unbindAll() }
        binding.cameraUi.isVisible = false
        binding.permissionPanel.isVisible = true
        setCaptureControlsEnabled(true)

        binding.permissionTitle.setText(R.string.permission_title)
        binding.permissionBody.setText(R.string.permission_body)
        val canAskAgain = requiredPermissions().any { shouldShowRequestPermissionRationale(it) }
        if (canAskAgain) {
            binding.permissionButton.setText(R.string.permission_allow)
            binding.permissionButton.setOnClickListener { permissionLauncher.launch(requiredPermissions()) }
        } else {
            binding.permissionButton.setText(R.string.permission_open_settings)
            binding.permissionButton.setOnClickListener { openAppSettings() }
        }
    }

    private fun showCameraError(t: Throwable) {
        Log.e(LOG_TAG, "Error de cámara", t)
        resetCaptureState()
        imageCapture = null
        runCatching { cameraProvider?.unbindAll() }
        binding.cameraUi.isVisible = false
        binding.permissionPanel.isVisible = true
        binding.permissionTitle.setText(R.string.camera_error_title)
        binding.permissionBody.setText(R.string.camera_error_body)
        binding.permissionButton.setText(R.string.camera_retry)
        binding.permissionButton.setOnClickListener {
            binding.permissionPanel.isVisible = false
            if (hasPermissions()) {
                if (cameraProvider == null) initCamera() else bindCamera()
            } else {
                showPermissionPanel()
            }
        }
    }

    private fun openAppSettings() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
            )
        }
    }

    // ---------------------------------------------------------------- CameraX

    private fun hasFlashHardware(): Boolean =
        packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)

    private fun startCameraIfNeeded() {
        if (cameraProvider == null) initCamera() else if (imageCapture == null) bindCamera()
    }

    private fun initCamera() {
        if (cameraStarting) return
        cameraStarting = true
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraStarting = false
            if (isDestroyed || isFinishing) return@addListener
            try {
                cameraProvider = future.get()
                bindCamera()
            } catch (t: Throwable) {
                showCameraError(t)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        if (capturing) return
        val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        if (!provider.hasCamera(selector)) {
            if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                lensFacing = CameraSelector.LENS_FACING_BACK
                bindCamera()
            } else {
                showCameraError(IllegalStateException("No hay cámara trasera disponible"))
            }
            return
        }

        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(binding.previewView.surfaceProvider)
        }
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setFlashMode(if (shouldUseFlash()) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF)
            .build()

        try {
            provider.unbindAll()
            provider.bindToLifecycle(this, selector, preview, capture)
            imageCapture = capture
            updateFlashUi()
        } catch (t: Throwable) {
            showCameraError(t)
        }
    }

    private fun shouldUseFlash(): Boolean =
        flashOn && lensFacing == CameraSelector.LENS_FACING_BACK && hasFlashHardware()

    private fun updateFlashUi() {
        binding.flashButton.isVisible =
            hasFlashHardware() && lensFacing == CameraSelector.LENS_FACING_BACK
        binding.flashButton.setImageResource(if (flashOn) R.drawable.ic_zap else R.drawable.ic_zap_off)
        binding.flashButton.contentDescription =
            getString(if (flashOn) R.string.cd_flash_on else R.string.cd_flash_off)
    }

    private fun toggleFlash() {
        if (capturing) return
        flashOn = !flashOn
        updateFlashUi()
        imageCapture?.flashMode =
            if (shouldUseFlash()) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
    }

    private fun toggleCamera() {
        if (capturing) return
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        updateFlashUi()
        bindCamera()
    }

    // ---------------------------------------------------------------- ráfaga

    private fun startBurst() {
        val capture = imageCapture ?: return
        if (capturing || !hasPermissions()) return

        capturing = true
        setCaptureControlsEnabled(false)

        val total = DeviceProfile.burstFrames(this)
        val burstDir = File(cacheDir, BURST_DIR)
        if (burstDir.exists()) burstDir.deleteRecursively()
        if (!burstDir.exists() && !burstDir.mkdirs()) {
            Log.e(LOG_TAG, "No se pudo crear la carpeta temporal de la ráfaga")
            onBurstFailed()
            return
        }

        binding.statusText.setText(R.string.capture_preparing)
        binding.statusText.isVisible = true

        val timer = StepTimer("rafaga")
        val files = ArrayList<File>(total)
        captureFrames(capture, total, 0, burstDir, timer, files)
    }

    /**
     * Captura los fotogramas uno a uno. La primera llamada sale del hilo principal y los
     * siguientes eslabones se encadenan en [cameraExecutor].
     */
    private fun captureFrames(
        capture: ImageCapture,
        total: Int,
        index: Int,
        dir: File,
        timer: StepTimer,
        files: ArrayList<File>
    ) {
        if (index >= total) {
            finishBurst(dir, files, timer)
            return
        }
        val file = File(dir, "frame_$index.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        try {
            capture.takePicture(options, cameraExecutor, object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    timer.mark("fotograma_$index")
                    files.add(file)
                    val captured = files.size
                    mainHandler.post {
                        if (!isDestroyed && capturing) {
                            binding.statusText.text =
                                getString(R.string.capturing_progress, captured, total)
                        }
                    }
                    captureFrames(capture, total, index + 1, dir, timer, files)
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.w(LOG_TAG, "Fallo al capturar el fotograma $index", exception)
                    finishBurst(dir, files, timer)
                }
            })
        } catch (t: Throwable) {
            Log.e(LOG_TAG, "Excepción al capturar el fotograma $index", t)
            finishBurst(dir, files, timer)
        }
    }

    /** Se ejecuta en [cameraExecutor] (o en el hilo principal si la primera captura falla al instante). */
    private fun finishBurst(dir: File, files: List<File>, timer: StepTimer) {
        if (files.isEmpty()) {
            timer.log("sin_fotogramas")
            mainHandler.post { if (!isDestroyed) onBurstFailed() }
            return
        }
        try {
            val best = SharpnessSelector.pickSharpest(files)
            timer.mark("seleccion")

            val takenAt = System.currentTimeMillis()
            val fileName = "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(takenAt)) + ".jpg"
            val saved = GallerySaver.saveJpeg(applicationContext, best, takenAt, fileName)
            timer.mark("guardar")

            val previewFile = File(dir, PREVIEW_NAME)
            if (best != previewFile) {
                if (previewFile.exists()) previewFile.delete()
                if (!best.renameTo(previewFile)) best.copyTo(previewFile, overwrite = true)
            }
            files.forEach { f -> if (f != best && f.exists()) f.delete() }
            if (best != previewFile && best.exists()) best.delete()
            timer.mark("vista_previa")

            val totalMs = timer.totalMs()
            val framesCaptured = files.size
            timer.log("fotogramas=$framesCaptured archivo=${saved.fileName}")
            prefs.saveLastResult(
                saved.uri.toString(),
                previewFile.absolutePath,
                saved.displayPath,
                framesCaptured,
                totalMs
            )
            mainHandler.post { if (!isDestroyed) onBurstSaved() }
        } catch (t: Throwable) {
            Log.e(LOG_TAG, "No se pudo guardar la foto", t)
            timer.log("error=${t.javaClass.simpleName}")
            mainHandler.post { if (!isDestroyed) onBurstFailed() }
        }
    }

    private fun onBurstSaved() {
        resetCaptureState()
        setCaptureControlsEnabled(true)
        loadThumbnail(prefs.lastPreviewPath)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            startActivity(Intent(this, ResultActivity::class.java))
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        }
    }

    private fun onBurstFailed() {
        resetCaptureState()
        setCaptureControlsEnabled(true)
        Toast.makeText(this, R.string.capture_failed, Toast.LENGTH_SHORT).show()
    }

    private fun resetCaptureState() {
        capturing = false
        if (::binding.isInitialized) {
            binding.statusText.isVisible = false
        }
    }

    private fun setCaptureControlsEnabled(enabled: Boolean) {
        binding.shutterButton.isEnabled = enabled
        binding.switchCameraButton.isEnabled = enabled
        binding.flashButton.isEnabled = enabled
        binding.settingsButton.isEnabled = enabled
        binding.shutterButton.alpha = if (enabled) 1f else 0.45f
        binding.switchCameraButton.alpha = if (enabled) 1f else 0.45f
    }

    // ---------------------------------------------------------------- miniatura

    private fun restoreThumbnail() {
        if (prefs.lastUri != null) loadThumbnail(prefs.lastPreviewPath)
    }

    private fun loadThumbnail(path: String?) {
        if (path == null) return
        ioExecutor.execute {
            val bitmap = ImageDecode.decode(path, 192) ?: return@execute
            mainHandler.post {
                if (isDestroyed) return@post
                binding.thumbnailImage.setImageBitmap(bitmap)
                binding.thumbnailImage.imageTintList = null
            }
        }
    }

    private companion object {
        const val BURST_DIR = "burst"
        const val PREVIEW_NAME = "ultima_original.jpg"
    }
}
