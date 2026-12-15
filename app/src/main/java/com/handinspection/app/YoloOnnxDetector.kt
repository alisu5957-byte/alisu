package com.handinspection.app

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

data class Detection(
    val classId: Int,
    val label: String,
    val confidence: Float,
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float
)

data class Stage1Result(
    val status: String, // "healthy" | "disease" | "waiting" | "no_model"
    val label: String,
    val arabicLabel: String,
    val confidence: Float,
    val detections: List<Detection>,
    val inferenceMs: Long,
    val annotated: Bitmap
)

class YoloOnnxDetector(context: Context) {
    private val appContext = context.applicationContext
    private val modelFile = File(appContext.filesDir, MODEL_FILENAME)
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var inputName: String = "images"
    private var inputW: Int = 640
    private var inputH: Int = 640

    val isLoaded: Boolean
        get() = session != null

    fun inputSizeLabel(): String = "${inputW}x${inputH}"

    companion object {
        const val MODEL_FILENAME = "veritaderm.onnx"
        private const val IOU_THRESHOLD = 0.45f

        // Exact class order verified directly from veritaderm.pt
        val CLASS_NAMES = arrayOf(
            "Acne",
            "Chicken Skin",
            "Eczema",
            "Leprosy",
            "Psoriasis",
            "Ringworm",
            "Warts",
            "Healthy"
        )

        private val ARABIC_MAP = mapOf(
            "healthy" to "سليم (لا يوجد مرض)",
            "acne" to "حب الشباب (Acne)",
            "chicken skin" to "جلد الدجاجة / التقرن الشعري (Chicken Skin)",
            "eczema" to "الأكزيما (Eczema)",
            "leprosy" to "الجذام (Leprosy)",
            "psoriasis" to "الصدفية (Psoriasis)",
            "ringworm" to "السعفة / الفطريات الحلقية (Ringworm)",
            "warts" to "الثآليل (Warts)",
            "waiting" to "بانتظار وضع اليد تحت الضوء الأبيض..."
        )

        fun toArabic(label: String): String =
            ARABIC_MAP[label.trim().lowercase(Locale.US)] ?: label
    }

    fun tryAutoLoad(): Result<String> {
        if (!modelFile.isFile || modelFile.length() < 1024L) {
            val copied = copyFromAssetsIfPresent()
            if (!copied) {
                return Result.failure(IllegalStateException("لم يتم العثور على $MODEL_FILENAME"))
            }
        }
        return loadFromFile(modelFile)
    }

    fun importAndLoad(uri: Uri): Result<String> {
        return try {
            val tmp = File(appContext.filesDir, "$MODEL_FILENAME.tmp")
            appContext.contentResolver.openInputStream(uri).use { input ->
                if (input == null) return Result.failure(IllegalStateException("تعذر فتح الملف المحدد"))
                FileOutputStream(tmp).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            if (tmp.length() < 1024L) {
                tmp.delete()
                return Result.failure(IllegalStateException("الملف صغير جداً أو غير صالح"))
            }
            close()
            if (modelFile.exists()) modelFile.delete()
            if (!tmp.renameTo(modelFile)) {
                tmp.copyTo(modelFile, overwrite = true)
                tmp.delete()
            }
            loadFromFile(modelFile)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun copyFromAssetsIfPresent(): Boolean {
        return try {
            val list = appContext.assets.list("") ?: return false
            if (!list.contains(MODEL_FILENAME)) return false
            appContext.assets.open(MODEL_FILENAME).use { input ->
                FileOutputStream(modelFile).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    private fun loadFromFile(file: File): Result<String> {
        return try {
            close()
            val ortEnv = OrtEnvironment.getEnvironment()
            val ortSession = OrtSession.SessionOptions().use { opts ->
                val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
                opts.setIntraOpNumThreads(threads)
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                ortEnv.createSession(file.absolutePath, opts)
            }
            val name = ortSession.inputNames.first()
            val info = ortSession.inputInfo[name]?.info as? TensorInfo
            if (info != null) {
                if (info.type == OnnxJavaType.FLOAT16) {
                    ortSession.close()
                    return Result.failure(
                        IllegalArgumentException("النموذج بصيغة FP16؛ يرجى تصديره بصيغة FP32 عبر scripts/export_model.py")
                    )
                }
                val shape = info.shape
                if (shape.size == 4) {
                    if (shape[2] > 0) inputH = shape[2].toInt()
                    if (shape[3] > 0) inputW = shape[3].toInt()
                }
            }
            env = ortEnv
            session = ortSession
            inputName = name
            val mb = file.length() / (1024f * 1024f)
            Result.success(String.format(Locale.US, "تم تحميل %s (%.1f MB · %dx%d)", file.name, mb, inputW, inputH))
        } catch (e: Exception) {
            close()
            Result.failure(e)
        }
    }

    @Synchronized
    fun detect(source: Bitmap, confThreshold: Float): Stage1Result {
        val out = source.copy(Bitmap.Config.ARGB_8888, true)
        val ortEnv = env
        val ortSession = session
        if (ortEnv == null || ortSession == null) {
            return Stage1Result("no_model", "No Model", "يرجى استيراد نموذج veritaderm.onnx أولاً", 0f, emptyList(), 0L, out)
        }

        val t0 = System.currentTimeMillis()
        val srcW = source.width
        val srcH = source.height
        val scale = min(inputW.toFloat() / srcW.toFloat(), inputH.toFloat() / srcH.toFloat())
        val newW = max(1, (srcW * scale).toInt())
        val newH = max(1, (srcH * scale).toInt())
        val padX = (inputW - newW) / 2f
        val padY = (inputH - newH) / 2f

        val letterbox = Bitmap.createBitmap(inputW, inputH, Bitmap.Config.ARGB_8888)
        val lbCanvas = Canvas(letterbox)
        lbCanvas.drawColor(Color.rgb(114, 114, 114))
        val dstRect = RectF(padX, padY, padX + newW, padY + newH)
        val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        lbCanvas.drawBitmap(source, Rect(0, 0, srcW, srcH), dstRect, drawPaint)

        val plane = inputW * inputH
        val pixels = IntArray(plane)
        letterbox.getPixels(pixels, 0, inputW, 0, 0, inputW, inputH)
        letterbox.recycle()

        val fb = ByteBuffer.allocateDirect(3 * plane * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        for (i in 0 until plane) fb.put(i, ((pixels[i] shr 16) and 0xFF) / 255f)
        for (i in 0 until plane) fb.put(plane + i, ((pixels[i] shr 8) and 0xFF) / 255f)
        for (i in 0 until plane) fb.put(2 * plane + i, (pixels[i] and 0xFF) / 255f)
        fb.rewind()

        val detections: List<Detection>
        OnnxTensor.createTensor(ortEnv, fb, longArrayOf(1L, 3L, inputH.toLong(), inputW.toLong())).use { tensor ->
            ortSession.run(Collections.singletonMap(inputName, tensor)).use { results ->
                val outTensor = results[0] as OnnxTensor
                val shape = outTensor.info.shape
                val outBuf = outTensor.floatBuffer
                val raw = FloatArray(outBuf.remaining())
                outBuf.get(raw)
                detections = parseDetections(raw, shape, confThreshold, scale, padX, padY, srcW, srcH)
            }
        }
        val elapsed = System.currentTimeMillis() - t0

        val diseased = detections.filter { !it.label.equals("Healthy", ignoreCase = true) }
        val healthy = detections.filter { it.label.equals("Healthy", ignoreCase = true) }

        val status: String
        val label: String
        val confidence: Float
        val boxColor: Int
        val banner: String
        when {
            diseased.isNotEmpty() -> {
                val top = diseased.maxBy { it.confidence }
                status = "disease"
                label = top.label
                confidence = top.confidence
                boxColor = Color.rgb(220, 38, 38)
                banner = String.format(Locale.US, "DISEASE: %s (%.1f%%)", label, confidence * 100f)
            }
            healthy.isNotEmpty() -> {
                val top = healthy.maxBy { it.confidence }
                status = "healthy"
                label = "Healthy"
                confidence = top.confidence
                boxColor = Color.rgb(22, 163, 74)
                banner = String.format(Locale.US, "HEALTHY (%.1f%%)", confidence * 100f)
            }
            else -> {
                status = "waiting"
                label = "Waiting"
                confidence = 0f
                boxColor = Color.rgb(148, 163, 184)
                banner = "Place hand under White LED..."
            }
        }

        drawUnifiedBox(out, detections, boxColor, banner)
        return Stage1Result(status, label, toArabic(label), confidence, detections, elapsed, out)
    }

    private fun parseDetections(
        raw: FloatArray,
        shape: LongArray,
        confThr: Float,
        scale: Float,
        padX: Float,
        padY: Float,
        srcW: Int,
        srcH: Int
    ): List<Detection> {
        val candidates = ArrayList<Detection>()
        if (shape.size == 3 && shape[2] == 6L && shape[1] <= 1000L) {
            // Optional end-to-end NMS output [1, N, 6]: x1, y1, x2, y2, score, cls
            val n = shape[1].toInt()
            for (i in 0 until n) {
                val base = i * 6
                val score = raw[base + 4]
                if (score < confThr) continue
                val clsId = raw[base + 5].toInt()
                val bx1 = ((raw[base] - padX) / scale).coerceIn(0f, srcW.toFloat())
                val by1 = ((raw[base + 1] - padY) / scale).coerceIn(0f, srcH.toFloat())
                val bx2 = ((raw[base + 2] - padX) / scale).coerceIn(0f, srcW.toFloat())
                val by2 = ((raw[base + 3] - padY) / scale).coerceIn(0f, srcH.toFloat())
                if (bx2 > bx1 && by2 > by1) {
                    candidates.add(Detection(clsId, className(clsId), score, bx1, by1, bx2, by2))
                }
            }
            return candidates
        }

        val dim1: Int
        val dim2: Int
        if (shape.size == 3) {
            dim1 = shape[1].toInt()
            dim2 = shape[2].toInt()
        } else if (shape.size == 2) {
            dim1 = shape[0].toInt()
            dim2 = shape[1].toInt()
        } else {
            return emptyList()
        }

        // Standard YOLOv11 export: [1, 4 + numClasses, 8400]
        val channelsFirst = dim1 < dim2
        val channels = if (channelsFirst) dim1 else dim2
        val numBoxes = if (channelsFirst) dim2 else dim1
        val numClasses = channels - 4
        if (numClasses <= 0) return emptyList()

        // Detect whether coordinates are normalized (0..1) or pixel (0..inputSize)
        var maxCoord = 0f
        val sampleCount = min(numBoxes, 200)
        for (i in 0 until sampleCount) {
            val wVal = if (channelsFirst) raw[2 * numBoxes + i] else raw[i * channels + 2]
            if (wVal > maxCoord) maxCoord = wVal
        }
        val coordScaleX = if (maxCoord <= 2.0f) inputW.toFloat() else 1f
        val coordScaleY = if (maxCoord <= 2.0f) inputH.toFloat() else 1f

        for (i in 0 until numBoxes) {
            var bestCls = -1
            var bestScore = confThr
            for (c in 0 until numClasses) {
                val score = if (channelsFirst) {
                    raw[(4 + c) * numBoxes + i]
                } else {
                    raw[i * channels + 4 + c]
                }
                if (score >= bestScore) {
                    bestScore = score
                    bestCls = c
                }
            }
            if (bestCls < 0) continue

            val cx = (if (channelsFirst) raw[i] else raw[i * channels]) * coordScaleX
            val cy = (if (channelsFirst) raw[numBoxes + i] else raw[i * channels + 1]) * coordScaleY
            val bw = (if (channelsFirst) raw[2 * numBoxes + i] else raw[i * channels + 2]) * coordScaleX
            val bh = (if (channelsFirst) raw[3 * numBoxes + i] else raw[i * channels + 3]) * coordScaleY

            val x1 = ((cx - bw * 0.5f - padX) / scale).coerceIn(0f, srcW.toFloat())
            val y1 = ((cy - bh * 0.5f - padY) / scale).coerceIn(0f, srcH.toFloat())
            val x2 = ((cx + bw * 0.5f - padX) / scale).coerceIn(0f, srcW.toFloat())
            val y2 = ((cy + bh * 0.5f - padY) / scale).coerceIn(0f, srcH.toFloat())
            if (x2 > x1 + 2f && y2 > y1 + 2f) {
                candidates.add(Detection(bestCls, className(bestCls), bestScore, x1, y1, x2, y2))
            }
        }
        return nms(candidates, IOU_THRESHOLD)
    }

    private fun nms(items: List<Detection>, iouThr: Float): List<Detection> {
        val sorted = items.sortedByDescending { it.confidence }
        val kept = ArrayList<Detection>()
        for (cand in sorted) {
            var suppressed = false
            for (prev in kept) {
                if (prev.classId == cand.classId && iou(prev, cand) > iouThr) {
                    suppressed = true
                    break
                }
            }
            if (!suppressed) kept.add(cand)
        }
        return kept
    }

    private fun iou(a: Detection, b: Detection): Float {
        val ix1 = max(a.x1, b.x1)
        val iy1 = max(a.y1, b.y1)
        val ix2 = min(a.x2, b.x2)
        val iy2 = min(a.y2, b.y2)
        val iw = max(0f, ix2 - ix1)
        val ih = max(0f, iy2 - iy1)
        val inter = iw * ih
        if (inter <= 0f) return 0f
        val areaA = (a.x2 - a.x1) * (a.y2 - a.y1)
        val areaB = (b.x2 - b.x1) * (b.y2 - b.y1)
        return inter / max(1e-6f, areaA + areaB - inter)
    }

    private fun className(id: Int): String =
        if (id in CLASS_NAMES.indices) CLASS_NAMES[id] else "Class_$id"

    private fun drawUnifiedBox(bmp: Bitmap, dets: List<Detection>, color: Int, banner: String) {
        val canvas = Canvas(bmp)
        val w = bmp.width.toFloat()
        val textSize = max(18f, w * 0.036f)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = Color.WHITE
            this.textSize = textSize
            isFakeBoldText = true
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        val pad = textSize * 0.4f
        val tw = textPaint.measureText(banner)

        if (dets.isNotEmpty()) {
            val x1 = dets.minOf { it.x1 }
            val y1 = dets.minOf { it.y1 }
            val x2 = dets.maxOf { it.x2 }
            val y2 = dets.maxOf { it.y2 }
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                style = Paint.Style.STROKE
                strokeWidth = max(3f, w * 0.006f)
            }
            canvas.drawRect(x1, y1, x2, y2, stroke)
            val bh = textSize + pad * 1.4f
            val by1 = max(0f, y1 - bh)
            val bx2 = min(w, x1 + tw + pad * 2f)
            canvas.drawRect(x1, by1, bx2, by1 + bh, bgPaint)
            canvas.drawText(banner, x1 + pad, by1 + bh - pad * 0.65f, textPaint)
        } else {
            bgPaint.color = Color.argb(190, 20, 26, 36)
            val bh = textSize + pad * 1.4f
            val rect = RectF(12f, 12f, min(w - 12f, 12f + tw + pad * 2f), 12f + bh)
            canvas.drawRoundRect(rect, 8f, 8f, bgPaint)
            canvas.drawText(banner, rect.left + pad, rect.bottom - pad * 0.65f, textPaint)
        }
    }

    @Synchronized
    fun close() {
        runCatching { session?.close() }
        session = null
    }
}
