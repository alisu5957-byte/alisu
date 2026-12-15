package com.handinspection.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight MJPEG reader scanning raw JPEG SOI (FF D8) / EOI (FF D9) markers.
 */
class MjpegStreamReader(
    private val wifiBinder: WifiBinder,
    private val onFrame: (Bitmap, Float) -> Unit,
    private val onError: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val latestBitmap = AtomicReference<Bitmap?>(null)
    private val frameCounter = AtomicLong(0L)
    @Volatile
    private var activeConn: HttpURLConnection? = null
    private var worker: Thread? = null

    val isRunning: Boolean
        get() = running.get()

    fun getLatestFrameCopy(): Bitmap? {
        val bmp = latestBitmap.get() ?: return null
        return runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
    }

    fun getFrameCount(): Long = frameCounter.get()

    fun start(streamUrl: String) {
        stop()
        val trimmed = streamUrl.trim()
        if (trimmed.isEmpty()) {
            onError("رابط البث فارغ")
            return
        }
        running.set(true)
        worker = Thread({
            readLoop(trimmed)
        }, "MjpegStreamReader").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        runCatching { activeConn?.disconnect() }
        activeConn = null
        runCatching { worker?.interrupt() }
        worker = null
    }

    private fun readLoop(url: String) {
        try {
            val conn = wifiBinder.openConnection(url).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 8000
                useCaches = false
                setRequestProperty("Accept", "multipart/x-mixed-replace, image/jpeg, */*")
            }
            activeConn = conn
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }

            val input = BufferedInputStream(conn.inputStream, 16 * 1024)
            val jpegBuf = ByteArrayOutputStream(64 * 1024)
            val chunk = ByteArray(4096)
            var prev = -1
            var inFrame = false
            var fpsStart = System.currentTimeMillis()
            var fpsCount = 0
            var currentFps = 0f

            while (running.get()) {
                val n = input.read(chunk)
                if (n < 0) break
                for (i in 0 until n) {
                    val b = chunk[i].toInt() and 0xFF
                    if (!inFrame) {
                        if (prev == 0xFF && b == 0xD8) {
                            jpegBuf.reset()
                            jpegBuf.write(0xFF)
                            jpegBuf.write(0xD8)
                            inFrame = true
                        }
                    } else {
                        jpegBuf.write(b)
                        if (jpegBuf.size() > 2 * 1024 * 1024) {
                            inFrame = false
                            jpegBuf.reset()
                        } else if (prev == 0xFF && b == 0xD9) {
                            inFrame = false
                            val bytes = jpegBuf.toByteArray()
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bmp != null) {
                                latestBitmap.set(bmp)
                                frameCounter.incrementAndGet()
                                fpsCount++
                                val now = System.currentTimeMillis()
                                val dt = now - fpsStart
                                if (dt >= 1000L) {
                                    currentFps = fpsCount * 1000f / dt
                                    fpsCount = 0
                                    fpsStart = now
                                }
                                onFrame(bmp, currentFps)
                            }
                        }
                    }
                    prev = b
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                running.set(false)
                onError(
                    "تعذر قراءة البث: ${e.localizedMessage ?: e.javaClass.simpleName}\n" +
                        "تأكد من الاتصال بشبكة HandInspection_CAM وإطفاء بيانات الجوال وإغلاق أي تبويب آخر مفتوح على الكاميرا."
                )
            }
        } finally {
            running.set(false)
            runCatching { activeConn?.disconnect() }
            activeConn = null
        }
    }
}
