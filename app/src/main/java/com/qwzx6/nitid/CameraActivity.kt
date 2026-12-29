package com.qwzx6.nitid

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
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Observer
import com.qwzx6.nitid.databinding.ActivityCameraBinding
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Pantalla de cámara: vista previa CameraX, zoom, botón de disparo y ráfaga en segundo plano.
 *
 * La ráfaga se captura en un hilo propio (nunca en el hilo de la interfaz) y la vista previa
 * sigue activa mientras tanto. Se guarda el fotograma más nítido como original.
 */
class CameraActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCameraBinding
    private val prefs by lazy { Prefs(this) }

    /** Un solo hilo para capturar y guardar: la interfaz nunca se bloquea. */
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var flashOn = false
    private var capturing = false
    private var cameraStarting = false
    private var permissionRequested = false
    private var requestedZoom = 1f
    private var pendingDigitalZoom = 1f

    /** CameraX avisa aquí cada vez que cambia el zoom (botones o pellizco). */
    private val zoomObserver = Observer<ZoomState> { _ ->
        updateZoomUi()
    }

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
        binding.zoom1x.setOnClickListener { onZoomButton(ZOOM_LEVELS[0]) }
        binding.zoom2x.setOnClickListener { onZoomButton(ZOOM_LEVELS[1]) }
        binding.zoom4x.setOnClickListener { onZoomButton(ZOOM_LEVELS[2]) }
        binding.zoom8x.setOnClickListener { onZoomButton(ZOOM_LEVELS[3]) }

        // Pellizcar con dos dedos sobre la vista previa: hasta 8x, con zoom digital si la cámara no llega.
        val scaleDetector =
            ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (capturing) return false
                    if (camera?.cameraInfo?.zoomState?.value == null) return false
                    applyZoom(requestedZoom * detector.scaleFactor)
                    return true
                }
            })
        binding.previewView.setOnTouchListener { view, event ->
            scaleDetector.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
            true
        }

        binding.permissionButton.setOnClickListener { permissionLauncher.launch(requiredPermissions()) }

        updateFlashUi()
        updateZoomUi()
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
        releaseCamera()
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
        releaseCamera()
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
            releaseCamera()
            val bound = provider.bindToLifecycle(this, selector, preview, capture)
            camera = bound
            imageCapture = capture
            requestedZoom = 1f
            bound.cameraInfo.zoomState.observe(this, zoomObserver)
            applyZoom(1f)
            updateFlashUi()
        } catch (t: Throwable) {
            showCameraError(t)
        }
    }

    private fun releaseCamera() {
        camera?.cameraInfo?.zoomState?.removeObserver(zoomObserver)
        camera = null
        imageCapture = null
    }

    // ---------------------------------------------------------------- zoom

    private fun onZoomButton(target: Float) {
        if (capturing) return
        applyZoom(target)
    }

    /**
     * Aplica el zoom pedido (1x..8x). Hasta el máximo de la cámara usa su zoom; el resto se
     * completa con zoom digital: se amplía la vista previa y se recorta el centro al guardar.
     */
    private fun applyZoom(target: Float) {
        val bound = camera ?: return
        val state = bound.cameraInfo.zoomState.value ?: return
        val total = target.coerceIn(1f, MAX_TOTAL_ZOOM)
        requestedZoom = total
        val cameraZoom = total.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        val digitalZoom = if (cameraZoom > 0f) maxOf(1f, total / cameraZoom) else 1f
        bound.cameraControl.setZoomRatio(cameraZoom)
        binding.previewView.scaleX = digitalZoom
        binding.previewView.scaleY = digitalZoom
        updateZoomUi()
    }

    private fun updateZoomUi() {
        if (!::binding.isInitialized) return
        val current = requestedZoom
        val buttons = listOf(
            binding.zoom1x to ZOOM_LEVELS[0],
            binding.zoom2x to ZOOM_LEVELS[1],
            binding.zoom4x to ZOOM_LEVELS[2],
            binding.zoom8x to ZOOM_LEVELS[3]
        )
        for ((button, target) in buttons) {
            val supported = target <= MAX_TOTAL_ZOOM + 0.001f
            button.isEnabled = supported && !capturing
            button.alpha = when {
                !supported -> 0.3f
                capturing -> 0.45f
                else -> 1f
            }
            button.isSelected = supported && abs(current - target) <= target * 0.06f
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

        val zoomState = camera?.cameraInfo?.zoomState?.value
        val cameraZoom = if (zoomState != null) {
            requestedZoom.coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
        } else {
            1f
        }
        pendingDigitalZoom = if (cameraZoom > 0f) maxOf(1f, requestedZoom / cameraZoom) else 1f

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
            // Aunque el fallo ocurra en el hilo principal, el cierre de la ráfaga y el
            // procesado siempre se ejecutan en segundo plano.
            cameraExecutor.execute { finishBurst(dir, files, timer) }
        }
    }

    /**
     * Cierra la ráfaga: elige el fotograma más nítido, guarda la original y, sin bloquear la
     * interfaz, procesa la ráfaga con Rust y guarda la mejorada como archivo aparte.
     *
     * Si el procesado falla, nunca se guarda la original haciéndola pasar por mejorada: se
     * elimina cualquier salida incompleta, se guarda el error y la pantalla de resultado lo dice.
     */
    private fun finishBurst(dir: File, files: List<File>, timer: StepTimer) {
        if (files.isEmpty()) {
            timer.log("sin_fotogramas")
            mainHandler.post { if (!isDestroyed) onBurstFailed() }
            return
        }
        try {
            val best = SharpnessSelector.pickSharpest(files)
            timer.mark("seleccion")

            val digitalZoom = pendingDigitalZoom.coerceAtLeast(1f)
            val takenAt = System.currentTimeMillis()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(takenAt))

            // 1) Original: si hay zoom digital, se recorta el centro; si no, se guarda intacta.
            val previewFile = File(dir, PREVIEW_NAME)
            if (previewFile.exists()) previewFile.delete()
            val originalSource: File
            if (digitalZoom > 1.001f) {
                val croppedOriginal = File(dir, "original_zoom.jpg")
                if (!ImageCrop.centerCropToFile(best, croppedOriginal, digitalZoom)) {
                    throw IllegalStateException("No se pudo aplicar el zoom a la original")
                }
                originalSource = croppedOriginal
                croppedOriginal.copyTo(previewFile, overwrite = true)
            } else {
                originalSource = best
                best.copyTo(previewFile, overwrite = true)
            }
            timer.mark("vista_previa")

            val originalName = "IMG_$stamp.jpg"
            val saved = GallerySaver.saveJpeg(applicationContext, originalSource, takenAt, originalName)
            timer.mark("guardar_original")

            // 2) Ráfaga ordenada: la referencia sin recortar primero; Rust aplica el zoom igual.
            val ordered = ArrayList<File>(files.size)
            ordered.add(best)
            files.forEach { f -> if (f != best && f.exists()) ordered.add(f) }

            mainHandler.post {
                if (!isDestroyed && capturing) {
                    binding.statusText.setText(R.string.capture_improving)
                    binding.statusText.isVisible = true
                }
            }

            // 4) Procesado en Rust. Cualquier fallo deja estado de error, nunca una mejora falsa.
            val improvedFile = File(dir, IMPROVED_NAME)
            if (improvedFile.exists()) improvedFile.delete()

            var improvedUri: String? = null
            var improvedDisplay: String? = null
            var improvedPreviewPath: String? = null
            var improvedStatus = Prefs.STATUS_ERROR
            var processingError: String? = null
            var steps: List<NativeProcessor.Step> = emptyList()
            var processingMs = 0L
            var processingAttempts = 0
            var noiseBefore = 0.0
            var noiseAfter = 0.0
            var aiMeanBefore = 0.0
            var aiMeanAfter = 0.0
            var aiMeanDiff = 0.0
            var aiBlendWeight = 0.0

            try {
                val enhancement = PhotoEnhancer.enhance(applicationContext, ordered, improvedFile, digitalZoom)
                timer.mark("mejora")
                steps = enhancement.steps
                processingMs = enhancement.totalMs
                processingAttempts = enhancement.attempts
                noiseBefore = enhancement.noiseBefore
                noiseAfter = enhancement.noiseAfter
                aiMeanBefore = enhancement.aiMeanBefore
                aiMeanAfter = enhancement.aiMeanAfter
                aiMeanDiff = enhancement.aiMeanDiff
                aiBlendWeight = enhancement.aiBlendWeight

                val enhanced = enhancement.output
                if (enhancement.ok && enhanced != null && enhanced.exists() && enhanced.length() > 0L) {
                    try {
                        // 5) La mejorada se guarda como archivo distinto de la original.
                        val improvedName = "IMG_${stamp}_nitid.jpg"
                        val savedImproved = GallerySaver.saveJpeg(applicationContext, enhanced, takenAt, improvedName)
                        timer.mark("guardar_mejorada")
                        improvedUri = savedImproved.uri.toString()
                        improvedDisplay = savedImproved.displayPath
                        improvedPreviewPath = enhanced.absolutePath
                        improvedStatus = Prefs.STATUS_OK
                    } catch (t: Throwable) {
                        Log.e(LOG_TAG, "No se pudo guardar la foto mejorada", t)
                        processingError = "No se pudo guardar la foto mejorada en la galería."
                        improvedStatus = Prefs.STATUS_ERROR
                        if (enhanced.exists()) enhanced.delete()
                        improvedUri = null
                        improvedDisplay = null
                        improvedPreviewPath = null
                    }
                } else {
                    processingError = enhancement.errorMessage ?: "No se pudo mejorar la foto."
                    improvedStatus = Prefs.STATUS_ERROR
                    if (improvedFile.exists()) improvedFile.delete()
                }
            } catch (t: Throwable) {
                Log.e(LOG_TAG, "Fallo inesperado al mejorar la foto", t)
                processingError = "El procesado falló de forma inesperada."
                improvedStatus = Prefs.STATUS_ERROR
                if (improvedFile.exists()) improvedFile.delete()
            }

            // 6) Limpiar los fotogramas temporales (se conservan las copias de vista previa).
            files.forEach { f -> if (f != previewFile && f.exists()) f.delete() }
            if (best != previewFile && best.exists()) best.delete()
            val zoomSource = File(dir, "original_zoom.jpg")
            if (zoomSource.exists()) zoomSource.delete()
            timer.mark("limpieza")

            val totalMs = timer.totalMs()
            val framesCaptured = files.size
            timer.log(
                "fotogramas=$framesCaptured original=${saved.fileName} " +
                    "mejorada=${improvedDisplay ?: "ninguna"} estado=$improvedStatus zoom=${"%.2f".format(Locale.US, digitalZoom)} " +
                    "intentos=$processingAttempts ruido=${"%.2f".format(Locale.US, noiseBefore)}->${"%.2f".format(Locale.US, noiseAfter)} " +
                    "ia_luma=${"%.1f".format(Locale.US, aiMeanBefore)}->${"%.1f".format(Locale.US, aiMeanAfter)}"
            )
            prefs.saveLastResult(
                uri = saved.uri.toString(),
                previewPath = previewFile.absolutePath,
                displayPath = saved.displayPath,
                frames = framesCaptured,
                totalMs = totalMs,
                improvedUri = improvedUri,
                improvedPreviewPath = improvedPreviewPath,
                improvedDisplayPath = improvedDisplay,
                processingStatus = improvedStatus,
                processingError = processingError,
                steps = steps,
                processingMs = processingMs,
                processingAttempts = processingAttempts,
                noiseBefore = noiseBefore,
                noiseAfter = noiseAfter,
                aiMeanBefore = aiMeanBefore,
                aiMeanAfter = aiMeanAfter,
                aiMeanDiff = aiMeanDiff,
                aiBlendWeight = aiBlendWeight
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
        pendingDigitalZoom = 1f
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
        updateZoomUi()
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
        const val IMPROVED_NAME = "ultima_mejorada.jpg"
        const val MAX_TOTAL_ZOOM = 8f
        val ZOOM_LEVELS = floatArrayOf(1f, 2f, 4f, 8f)
    }
}
