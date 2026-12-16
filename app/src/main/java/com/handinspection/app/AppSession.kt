package com.handinspection.app

import android.content.Context
import android.graphics.Bitmap

enum class CameraSource(val key: String) {
    ESP32("esp32"),
    PHONE("phone");

    companion object {
        fun fromKey(key: String?): CameraSource =
            if (key == PHONE.key) PHONE else ESP32
    }
}

/**
 * Holds heavy runtime objects & UI state across Activity recreations
 * (rotation, tablet resizing, split-screen) so the ONNX model never reloads
 * and captured UV/AI results stay visible.
 */
object AppSession {
    @Volatile
    var detector: YoloOnnxDetector? = null
        private set

    var wifiBinder: WifiBinder? = null
        private set

    var esp32: Esp32Client? = null
        private set

    var wifiBound: Boolean = false
    var modelStatusText: String = "جاري فحص النموذج..."
    var modelStatusState: Int = 0 // 0=loading, 1=ready, 2=missing, 3=error
    var modelInitStarted: Boolean = false

    var activeStage: Int = 1
    var stage1Passed: Boolean = false
    var cameraSource: CameraSource = CameraSource.ESP32
    var isCameraWanted: Boolean = false
    var isLiveAiWanted: Boolean = false
    var useFrontCamera: Boolean = false
    var torchOn: Boolean = false
    var uvReviewMode: Boolean = false
    var uvShowRaw: Boolean = false
    var calibExpanded: Boolean = false
    var settingsExpanded: Boolean = false
    var currentLedMode: String = "OFF"

    var lastLoadedImage: Bitmap? = null
    var lastStage1Result: Stage1Result? = null
    var preparedUv: PreparedHsv? = null
    var lastUvResult: UvResult? = null

    private var initialized = false
    @Volatile
    private var wifiListener: ((Boolean) -> Unit)? = null

    @Synchronized
    fun ensureInit(context: Context, store: CalibrationStore) {
        val appCtx = context.applicationContext
        if (!initialized) {
            cameraSource = CameraSource.fromKey(store.cameraSource)
            val binder = WifiBinder(appCtx) { bound ->
                wifiBound = bound
                wifiListener?.invoke(bound)
            }
            binder.start()
            wifiBinder = binder
            esp32 = Esp32Client(binder).apply { baseUrl = store.espUrl }
            detector = YoloOnnxDetector(appCtx)
            initialized = true
        }
    }

    fun setWifiListener(listener: ((Boolean) -> Unit)?) {
        wifiListener = listener
        listener?.invoke(wifiBound)
    }
}
