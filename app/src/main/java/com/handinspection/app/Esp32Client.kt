package com.handinspection.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class EspResponse(val ok: Boolean, val message: String)

class Esp32Client(private val wifiBinder: WifiBinder) {

    @Volatile
    var baseUrl: String = "http://192.168.4.1"

    suspend fun setLedMode(mode: String): EspResponse = withContext(Dispatchers.IO) {
        val clean = baseUrl.trim().trimEnd('/')
        if (clean.isEmpty()) return@withContext EspResponse(false, "عنوان ESP32 فارغ")
        val target = "$clean/led?mode=$mode"
        requestGet(target, "تم ضبط الإضاءة على ${mode.uppercase()}")
    }

    suspend fun setResolution(size: String): EspResponse = withContext(Dispatchers.IO) {
        val clean = baseUrl.trim().trimEnd('/')
        if (clean.isEmpty()) return@withContext EspResponse(false, "عنوان ESP32 فارغ")
        val target = "$clean/res?size=$size"
        requestGet(target, "تم تغيير الدقة إلى ${size.uppercase()}")
    }

    private fun requestGet(url: String, okMessage: String): EspResponse {
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = wifiBinder.openConnection(url).apply {
                requestMethod = "GET"
                connectTimeout = 2500
                readTimeout = 2500
                useCaches = false
                setRequestProperty("Connection", "close")
            }
            val code = conn.responseCode
            if (code in 200..299) {
                EspResponse(true, okMessage)
            } else {
                EspResponse(false, "استجابة غير متوقعة (HTTP $code)")
            }
        } catch (e: Exception) {
            EspResponse(false, "تعذر الاتصال بـ ESP32: ${e.localizedMessage ?: e.javaClass.simpleName}")
        } finally {
            conn?.disconnect()
        }
    }
}
