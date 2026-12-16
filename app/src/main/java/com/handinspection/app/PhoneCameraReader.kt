package com.handinspection.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Looper
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Streams frames from the device's built-in front/back camera via CameraX ImageAnalysis,
 * producing upright ARGB_8888 Bitmaps identical to MjpegStreamReader.
 */
class PhoneCameraReader(
    context: Context,
    private val onFrame: (Bitmap, Float) -> Unit,
    private val onError: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val mainExecutor = ContextCompat.getMainExecutor(appContext)
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private val running = AtomicBoolean(false)
    private val latestBitmap = AtomicReference<Bitmap?>(null)
    private val frameCounter = AtomicLong(0L)

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var boundAnalysis: ImageAnalysis? = null
    private var fpsStart = 0L
    private var fpsCount = 0
    private var currentFps = 0f

    val isRunning: Boolean
        get() = running.get()

    fun getLatestFrameCopy(): Bitmap? {
        val bmp = latestBitmap.get() ?: return null
        return runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
    }

    fun getFrameCount(): Long = frameCounter.get()

    fun start(
        lifecycleOwner: LifecycleOwner,
        useFront: Boolean,
        targetRotation: Int,
        enableTorch: Boolean,
        onStarted: (hasFlash: Boolean) -> Unit
    ) {
        stop()
        running.set(true)
        fpsStart = System.currentTimeMillis()
        fpsCount = 0
        currentFps = 0f

        val future = ProcessCameraProvider.getInstance(appContext)
        future.addListener({
            if (!running.get()) return@addListener
            try {
                val provider = future.get()
                cameraProvider = provider
                provider.unbindAll()

                val selector = if (useFront) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }

                val resSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(960, 720),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()

                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setTargetRotation(targetRotation)
                    .build()

                analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                    handleFrame(imageProxy, useFront)
                }

                boundAnalysis = analysis
                val bound = provider.bindToLifecycle(lifecycleOwner, selector, analysis)
                camera = bound
                val hasFlash = bound.cameraInfo.hasFlashUnit() && !useFront
                if (hasFlash && enableTorch) {
                    bound.cameraControl.enableTorch(true)
                }
                onStarted(hasFlash)
            } catch (e: Exception) {
                running.set(false)
                onError("تعذر تشغيل كاميرا الهاتف: ${e.localizedMessage ?: e.javaClass.simpleName}")
            }
        }, mainExecutor)
    }

    fun setTorch(enabled: Boolean): Boolean {
        val cam = camera ?: return false
        if (!cam.cameraInfo.hasFlashUnit()) return false
        cam.cameraControl.enableTorch(enabled)
        return true
    }

    fun stop() {
        running.set(false)
        val cleanup = {
            runCatching { camera?.cameraControl?.enableTorch(false) }
            val useCase = boundAnalysis
            if (useCase != null) {
                runCatching { cameraProvider?.unbind(useCase) }
                boundAnalysis = null
            }
            camera = null
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cleanup()
        } else {
            mainExecutor.execute(cleanup)
        }
    }

    fun release() {
        stop()
        runCatching { analysisExecutor.shutdownNow() }
    }

    private fun handleFrame(imageProxy: ImageProxy, mirror: Boolean) {
        try {
            if (!running.get()) return
            val raw = imageProxy.toBitmap()
            val rot = imageProxy.imageInfo.rotationDegrees
            val upright = if (rot != 0 || mirror) {
                val m = Matrix()
                if (rot != 0) m.postRotate(rot.toFloat())
                if (mirror) m.postScale(-1f, 1f)
                val transformed = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                if (transformed !== raw) raw.recycle()
                transformed
            } else {
                raw
            }
            latestBitmap.set(upright)
            frameCounter.incrementAndGet()
            fpsCount++
            val now = System.currentTimeMillis()
            val dt = now - fpsStart
            if (dt >= 1000L) {
                currentFps = fpsCount * 1000f / dt
                fpsCount = 0
                fpsStart = now
            }
            onFrame(upright, currentFps)
        } catch (_: Exception) {
            // Skip malformed frame silently
        } finally {
            imageProxy.close()
        }
    }
}
