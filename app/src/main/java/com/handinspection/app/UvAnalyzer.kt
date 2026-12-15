package com.handinspection.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class UvConfig(
    val hMin: Int = 30,
    val hMax: Int = 65,
    val sMin: Int = 30,
    val sMax: Int = 255,
    val vMin: Int = 150,
    val vMax: Int = 255,
    val handVMin: Int = 140,
    val handVMargin: Int = 25,
    val handGrowPx: Int = 25,
    val passThreshold: Float = 80f
)

class PreparedHsv(
    val source: Bitmap,
    val width: Int,
    val height: Int,
    val h: ByteArray,
    val s: ByteArray,
    val v: ByteArray
)

data class UvResult(
    val coveragePct: Float?,
    val handPixels: Int,
    val glowPixels: Int,
    val overlay: Bitmap,
    val glowMask: Bitmap
)

/**
 * Pure-Kotlin port of uv_snapshot.py using OpenCV HSV scale (H: 0..179, S/V: 0..255),
 * separable Gaussian blur, O(W*H) morphology, and exact Euclidean distance transform.
 */
object UvAnalyzer {
    const val MAX_SIDE = 800
    const val MIN_HAND_AREA = 0.02f

    // Exact 7-tap Gaussian kernel matching OpenCV sigma=1.4 (ksize=7, sigma=0)
    private val GAUSS_7 = floatArrayOf(
        0.036633f, 0.111281f, 0.216745f, 0.270682f, 0.216745f, 0.111281f, 0.036633f
    )

    fun fit(bitmap: Bitmap, maxSide: Int = MAX_SIDE): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = max(w, h)
        if (longest <= maxSide) {
            return bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
        val scale = maxSide.toFloat() / longest.toFloat()
        val nw = max(1, (w * scale).toInt())
        val nh = max(1, (h * scale).toInt())
        return Bitmap.createScaledBitmap(bitmap, nw, nh, true)
    }

    fun prepare(bitmap: Bitmap): PreparedHsv {
        val src = fit(bitmap)
        val w = src.width
        val h = src.height
        val n = w * h
        val pixels = IntArray(n)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val r = FloatArray(n)
        val g = FloatArray(n)
        val b = FloatArray(n)
        for (i in 0 until n) {
            val p = pixels[i]
            r[i] = ((p shr 16) and 0xFF).toFloat()
            g[i] = ((p shr 8) and 0xFF).toFloat()
            b[i] = (p and 0xFF).toFloat()
        }

        val rBlur = gaussianBlur7(r, w, h)
        val gBlur = gaussianBlur7(g, w, h)
        val bBlur = gaussianBlur7(b, w, h)

        val hArr = ByteArray(n)
        val sArr = ByteArray(n)
        val vArr = ByteArray(n)

        for (i in 0 until n) {
            val rf = rBlur[i].coerceIn(0f, 255f)
            val gf = gBlur[i].coerceIn(0f, 255f)
            val bf = bBlur[i].coerceIn(0f, 255f)
            val cMax = max(rf, max(gf, bf))
            val cMin = min(rf, min(gf, bf))
            val diff = cMax - cMin

            val vVal = cMax.roundToInt().coerceIn(0, 255)
            val sVal = if (cMax > 0f) (255f * diff / cMax).roundToInt().coerceIn(0, 255) else 0
            var hDeg = when {
                diff <= 0f -> 0f
                cMax == rf -> 60f * ((gf - bf) / diff)
                cMax == gf -> 120f + 60f * ((bf - rf) / diff)
                else -> 240f + 60f * ((rf - gf) / diff)
            }
            if (hDeg < 0f) hDeg += 360f
            val hVal = (hDeg * 0.5f).roundToInt().coerceIn(0, 179)

            hArr[i] = hVal.toByte()
            sArr[i] = sVal.toByte()
            vArr[i] = vVal.toByte()
        }

        return PreparedHsv(src, w, h, hArr, sArr, vArr)
    }

    fun analyze(prep: PreparedHsv, cfg: UvConfig): UvResult {
        val w = prep.width
        val h = prep.height
        val n = w * h

        val hand = segmentHand(prep, cfg.handVMin, cfg.handVMargin, cfg.handGrowPx)
        var handPx = 0
        for (i in 0 until n) if (hand[i].toInt() != 0) handPx++

        if (handPx < MIN_HAND_AREA * n) {
            val empty = ByteArray(n)
            val overlay = drawOverlay(prep.source, null, hand, empty, cfg.passThreshold)
            val maskBmp = maskToBitmap(empty, w, h)
            return UvResult(null, handPx, 0, overlay, maskBmp)
        }

        val glow = glowMask(prep, cfg)
        val inside = ByteArray(n)
        var glowPx = 0
        for (i in 0 until n) {
            if (hand[i].toInt() != 0 && glow[i].toInt() != 0) {
                inside[i] = 1
                glowPx++
            }
        }
        val pct = 100f * glowPx.toFloat() / handPx.toFloat()
        val overlay = drawOverlay(prep.source, pct, hand, inside, cfg.passThreshold)
        val maskBmp = maskToBitmap(inside, w, h)
        return UvResult(pct, handPx, glowPx, overlay, maskBmp)
    }

    private fun segmentHand(prep: PreparedHsv, vMin: Int, vMargin: Int, growPx: Int): ByteArray {
        val w = prep.width
        val h = prep.height
        val n = w * h
        val rawSeed = ByteArray(n)
        for (i in 0 until n) {
            if ((prep.v[i].toInt() and 0xFF) >= vMin) rawSeed[i] = 1
        }
        val seed = clean(rawSeed, w, h)
        var hasSeed = false
        for (i in 0 until n) {
            if (seed[i].toInt() != 0) {
                hasSeed = true
                break
            }
        }
        if (!hasSeed) return seed

        val radius = max(1, growPx / 2).toFloat()
        val near = dilateDisk(seed, w, h, radius)
        val weakThr = max(0, vMin - vMargin)
        val combined = ByteArray(n)
        for (i in 0 until n) {
            if (seed[i].toInt() != 0 || (near[i].toInt() != 0 && (prep.v[i].toInt() and 0xFF) >= weakThr)) {
                combined[i] = 1
            }
        }
        return clean(combined, w, h)
    }

    private fun glowMask(prep: PreparedHsv, cfg: UvConfig): ByteArray {
        val n = prep.width * prep.height
        val loH = min(cfg.hMin, cfg.hMax)
        val hiH = max(cfg.hMin, cfg.hMax)
        val loS = min(cfg.sMin, cfg.sMax)
        val hiS = max(cfg.sMin, cfg.sMax)
        val loV = min(cfg.vMin, cfg.vMax)
        val hiV = max(cfg.vMin, cfg.vMax)
        val raw = ByteArray(n)
        for (i in 0 until n) {
            val hv = prep.h[i].toInt() and 0xFF
            val sv = prep.s[i].toInt() and 0xFF
            val vv = prep.v[i].toInt() and 0xFF
            if (hv in loH..hiH && sv in loS..hiS && vv in loV..hiV) {
                raw[i] = 1
            }
        }
        return morphOpenBox(raw, prep.width, prep.height, 1) // 3x3
    }

    private fun clean(mask: ByteArray, w: Int, h: Int): ByteArray {
        var m = morphCloseBox(mask, w, h, 4) // 9x9
        m = morphOpenBox(m, w, h, 2)         // 5x5
        m = keepLargestComponent(m, w, h)
        return fillHoles(m, w, h)
    }

    private fun gaussianBlur7(src: FloatArray, w: Int, h: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val dst = FloatArray(w * h)
        val r = 3
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var sum = 0f
                for (k in -r..r) {
                    val xx = (x + k).coerceIn(0, w - 1)
                    sum += src[row + xx] * GAUSS_7[k + r]
                }
                tmp[row + x] = sum
            }
        }
        for (y in 0 until h) {
            for (x in 0 until w) {
                var sum = 0f
                for (k in -r..r) {
                    val yy = (y + k).coerceIn(0, h - 1)
                    sum += tmp[yy * w + x] * GAUSS_7[k + r]
                }
                dst[y * w + x] = sum
            }
        }
        return dst
    }

    private fun morphCloseBox(mask: ByteArray, w: Int, h: Int, radius: Int): ByteArray =
        erodeBox(dilateBox(mask, w, h, radius), w, h, radius)

    private fun morphOpenBox(mask: ByteArray, w: Int, h: Int, radius: Int): ByteArray =
        dilateBox(erodeBox(mask, w, h, radius), w, h, radius)

    private fun dilateBox(mask: ByteArray, w: Int, h: Int, radius: Int): ByteArray {
        val tmp = ByteArray(w * h)
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            var count = 0
            for (x in 0..min(radius, w - 1)) count += mask[row + x].toInt()
            for (x in 0 until w) {
                if (count > 0) tmp[row + x] = 1
                val rem = x - radius
                if (rem >= 0) count -= mask[row + rem].toInt()
                val add = x + radius + 1
                if (add < w) count += mask[row + add].toInt()
            }
        }
        for (x in 0 until w) {
            var count = 0
            for (y in 0..min(radius, h - 1)) count += tmp[y * w + x].toInt()
            for (y in 0 until h) {
                if (count > 0) out[y * w + x] = 1
                val rem = y - radius
                if (rem >= 0) count -= tmp[rem * w + x].toInt()
                val add = y + radius + 1
                if (add < h) count += tmp[add * w + x].toInt()
            }
        }
        return out
    }

    private fun erodeBox(mask: ByteArray, w: Int, h: Int, radius: Int): ByteArray {
        val tmp = ByteArray(w * h)
        val out = ByteArray(w * h)
        val kSize = 2 * radius + 1
        for (y in 0 until h) {
            val row = y * w
            var count = 0
            for (k in -radius..radius) {
                val xx = k.coerceIn(0, w - 1)
                count += mask[row + xx].toInt()
            }
            for (x in 0 until w) {
                if (count == kSize) tmp[row + x] = 1
                val rem = (x - radius).coerceIn(0, w - 1)
                val add = (x + radius + 1).coerceIn(0, w - 1)
                count += mask[row + add].toInt() - mask[row + rem].toInt()
            }
        }
        for (x in 0 until w) {
            var count = 0
            for (k in -radius..radius) {
                val yy = k.coerceIn(0, h - 1)
                count += tmp[yy * w + x].toInt()
            }
            for (y in 0 until h) {
                if (count == kSize) out[y * w + x] = 1
                val rem = (y - radius).coerceIn(0, h - 1)
                val add = (y + radius + 1).coerceIn(0, h - 1)
                count += tmp[add * w + x].toInt() - tmp[rem * w + x].toInt()
            }
        }
        return out
    }

    /** Exact O(W*H) disk dilation via Felzenszwalb-Huttenlocher squared Euclidean distance transform. */
    private fun dilateDisk(mask: ByteArray, w: Int, h: Int, radius: Float): ByteArray {
        val inf = 1e15
        val d = DoubleArray(w * h) { i -> if (mask[i].toInt() != 0) 0.0 else inf }
        val maxDim = max(w, h)
        val v = IntArray(maxDim)
        val z = DoubleArray(maxDim + 1)
        val f = DoubleArray(maxDim)

        // Transform columns
        for (x in 0 until w) {
            for (y in 0 until h) f[y] = d[y * w + x]
            edt1d(f, h, v, z)
            for (y in 0 until h) d[y * w + x] = f[y]
        }
        // Transform rows
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) f[x] = d[row + x]
            edt1d(f, w, v, z)
            for (x in 0 until w) d[row + x] = f[x]
        }

        val r2 = radius.toDouble() * radius.toDouble()
        return ByteArray(w * h) { i -> if (d[i] <= r2) 1 else 0 }
    }

    private fun edt1d(f: DoubleArray, n: Int, v: IntArray, z: DoubleArray) {
        var k = 0
        v[0] = 0
        z[0] = Double.NEGATIVE_INFINITY
        z[1] = Double.POSITIVE_INFINITY
        for (q in 1 until n) {
            var s: Double
            while (true) {
                val vk = v[k]
                s = ((f[q] + q * q) - (f[vk] + vk * vk)) / (2.0 * (q - vk))
                if (s > z[k] || k == 0) break
                k--
            }
            if (s <= z[k]) {
                v[0] = q
                z[0] = Double.NEGATIVE_INFINITY
                z[1] = Double.POSITIVE_INFINITY
            } else {
                k++
                v[k] = q
                z[k] = s
                z[k + 1] = Double.POSITIVE_INFINITY
            }
        }
        val out = DoubleArray(n)
        var kk = 0
        for (q in 0 until n) {
            while (z[kk + 1] < q) kk++
            val dx = q - v[kk]
            out[q] = dx * dx + f[v[kk]]
        }
        System.arraycopy(out, 0, f, 0, n)
    }

    private fun keepLargestComponent(mask: ByteArray, w: Int, h: Int): ByteArray {
        val n = w * h
        val labels = IntArray(n)
        val queue = IntArray(n)
        var currentLabel = 0
        var bestLabel = 0
        var bestArea = 0

        for (i in 0 until n) {
            if (mask[i].toInt() == 0 || labels[i] != 0) continue
            currentLabel++
            var head = 0
            var tail = 0
            queue[tail++] = i
            labels[i] = currentLabel
            var area = 0
            while (head < tail) {
                val idx = queue[head++]
                area++
                val cx = idx % w
                val cy = idx / w
                val y0 = max(0, cy - 1)
                val y1 = min(h - 1, cy + 1)
                val x0 = max(0, cx - 1)
                val x1 = min(w - 1, cx + 1)
                for (ny in y0..y1) {
                    val row = ny * w
                    for (nx in x0..x1) {
                        val nIdx = row + nx
                        if (mask[nIdx].toInt() != 0 && labels[nIdx] == 0) {
                            labels[nIdx] = currentLabel
                            queue[tail++] = nIdx
                        }
                    }
                }
            }
            if (area > bestArea) {
                bestArea = area
                bestLabel = currentLabel
            }
        }

        if (bestLabel == 0) return ByteArray(n)
        return ByteArray(n) { i -> if (labels[i] == bestLabel) 1 else 0 }
    }

    private fun fillHoles(mask: ByteArray, w: Int, h: Int): ByteArray {
        val n = w * h
        val exterior = ByteArray(n)
        val queue = IntArray(n)
        var head = 0
        var tail = 0

        fun pushIfZero(idx: Int) {
            if (mask[idx].toInt() == 0 && exterior[idx].toInt() == 0) {
                exterior[idx] = 1
                queue[tail++] = idx
            }
        }

        for (x in 0 until w) {
            pushIfZero(x)
            pushIfZero((h - 1) * w + x)
        }
        for (y in 0 until h) {
            pushIfZero(y * w)
            pushIfZero(y * w + (w - 1))
        }

        while (head < tail) {
            val idx = queue[head++]
            val x = idx % w
            val y = idx / w
            if (x > 0) pushIfZero(idx - 1)
            if (x + 1 < w) pushIfZero(idx + 1)
            if (y > 0) pushIfZero(idx - w)
            if (y + 1 < h) pushIfZero(idx + w)
        }

        return ByteArray(n) { i -> if (exterior[i].toInt() == 0) 1 else 0 }
    }

    private fun drawOverlay(
        src: Bitmap,
        pct: Float?,
        hand: ByteArray,
        inside: ByteArray,
        passThreshold: Float
    ): Bitmap {
        val w = src.width
        val h = src.height
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val pixels = IntArray(w * h)
        out.getPixels(pixels, 0, w, 0, 0, w, h)

        val cyan = Color.rgb(0, 235, 255)
        val orange = Color.rgb(255, 80, 0)

        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                if (hand[i].toInt() != 0) {
                    val isEdge = hand[i - 1].toInt() == 0 || hand[i + 1].toInt() == 0 ||
                        hand[i - w].toInt() == 0 || hand[i + w].toInt() == 0
                    if (isEdge) {
                        pixels[i] = cyan
                        pixels[i + 1] = cyan
                    } else if (inside[i].toInt() != 0) {
                        val isGlowEdge = inside[i - 1].toInt() == 0 || inside[i + 1].toInt() == 0 ||
                            inside[i - w].toInt() == 0 || inside[i + w].toInt() == 0
                        if (isGlowEdge) {
                            pixels[i] = orange
                        }
                    }
                }
            }
        }
        out.setPixels(pixels, 0, w, 0, 0, w, h)

        val canvas = Canvas(out)
        val label = if (pct == null) "No hand" else String.format(Locale.US, "Coverage: %.1f%%", pct)
        val textColor = when {
            pct == null -> Color.rgb(180, 180, 180)
            pct >= passThreshold -> Color.rgb(34, 220, 100)
            else -> Color.rgb(255, 190, 50)
        }
        val textSize = max(20f, w * 0.042f)
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor
            this.textSize = textSize
            isFakeBoldText = true
        }
        val tw = tp.measureText(label)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(200, 10, 14, 22)
        }
        val pad = textSize * 0.45f
        val rect = RectF(12f, 12f, 12f + tw + pad * 2f, 12f + textSize + pad * 1.4f)
        canvas.drawRoundRect(rect, 10f, 10f, bg)
        canvas.drawText(label, rect.left + pad, rect.bottom - pad * 0.65f, tp)
        return out
    }

    private fun maskToBitmap(mask: ByteArray, w: Int, h: Int): Bitmap {
        val pixels = IntArray(w * h) { i ->
            if (mask[i].toInt() != 0) Color.rgb(74, 222, 128) else Color.BLACK
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
