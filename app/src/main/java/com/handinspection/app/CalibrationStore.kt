package com.handinspection.app

import android.content.Context

class CalibrationStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("hand_inspection_prefs", Context.MODE_PRIVATE)

    var cameraSource: String
        get() = prefs.getString("camera_source", CameraSource.ESP32.key) ?: CameraSource.ESP32.key
        set(value) { prefs.edit().putString("camera_source", value).apply() }

    var espUrl: String
        get() = prefs.getString("esp_url", "http://192.168.4.1") ?: "http://192.168.4.1"
        set(value) { prefs.edit().putString("esp_url", value.trim()).apply() }

    var streamUrl: String
        get() = prefs.getString("stream_url", "http://192.168.4.1:81/stream") ?: "http://192.168.4.1:81/stream"
        set(value) { prefs.edit().putString("stream_url", value.trim()).apply() }

    var confidence: Int
        get() = prefs.getInt("confidence", 35).coerceIn(10, 90)
        set(value) { prefs.edit().putInt("confidence", value).apply() }

    var autoLed: Boolean
        get() = prefs.getBoolean("auto_led", true)
        set(value) { prefs.edit().putBoolean("auto_led", value).apply() }

    var soundAlert: Boolean
        get() = prefs.getBoolean("sound_alert", true)
        set(value) { prefs.edit().putBoolean("sound_alert", value).apply() }

    fun loadUvConfig(): UvConfig = UvConfig(
        hMin = prefs.getInt("h_min", 30).coerceIn(0, 179),
        hMax = prefs.getInt("h_max", 65).coerceIn(0, 179),
        sMin = prefs.getInt("s_min", 30).coerceIn(0, 255),
        sMax = prefs.getInt("s_max", 255).coerceIn(0, 255),
        vMin = prefs.getInt("v_min", 150).coerceIn(0, 255),
        vMax = prefs.getInt("v_max", 255).coerceIn(0, 255),
        handVMin = prefs.getInt("hand_v_min", 140).coerceIn(0, 255),
        handVMargin = prefs.getInt("hand_v_margin", 25).coerceIn(0, 80),
        handGrowPx = prefs.getInt("hand_grow_px", 25).coerceIn(1, 60),
        passThreshold = prefs.getInt("pass_threshold", 80).coerceIn(20, 100).toFloat()
    )

    fun saveUvConfig(cfg: UvConfig) {
        prefs.edit()
            .putInt("h_min", cfg.hMin)
            .putInt("h_max", cfg.hMax)
            .putInt("s_min", cfg.sMin)
            .putInt("s_max", cfg.sMax)
            .putInt("v_min", cfg.vMin)
            .putInt("v_max", cfg.vMax)
            .putInt("hand_v_min", cfg.handVMin)
            .putInt("hand_v_margin", cfg.handVMargin)
            .putInt("hand_grow_px", cfg.handGrowPx)
            .putInt("pass_threshold", cfg.passThreshold.toInt())
            .apply()
    }
}
