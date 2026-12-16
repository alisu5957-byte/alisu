package com.handinspection.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SavedReport(val folderPath: String, val shareUris: ArrayList<Uri>)

object ReportExporter {

    private fun reportDir(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
        val dir = File(base, "HandInspectionReports")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun stamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun saveJpeg(file: File, bmp: Bitmap) {
        FileOutputStream(file).use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
    }

    private fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    fun saveStage1(context: Context, res: Stage1Result): SavedReport {
        val dir = reportDir(context)
        val ts = stamp()
        val imgFile = File(dir, "stage1_$ts.jpg")
        val jsonFile = File(dir, "stage1_$ts.json")
        saveJpeg(imgFile, res.annotated)

        val dets = JSONArray()
        for (d in res.detections) {
            dets.put(
                JSONObject()
                    .put("label", d.label)
                    .put("confidence", d.confidence.toDouble())
                    .put(
                        "box",
                        JSONArray().apply {
                            put(d.x1.toDouble())
                            put(d.y1.toDouble())
                            put(d.x2.toDouble())
                            put(d.y2.toDouble())
                        }
                    )
            )
        }
        val root = JSONObject()
            .put("timestamp", ts)
            .put("stage", "skin_disease")
            .put("status", res.status)
            .put("label", res.label)
            .put("arabic_label", res.arabicLabel)
            .put("confidence", res.confidence.toDouble())
            .put("inference_ms", res.inferenceMs)
            .put("detections", dets)
        jsonFile.writeText(root.toString(2), Charsets.UTF_8)

        return SavedReport(dir.absolutePath, arrayListOf(uriFor(context, imgFile), uriFor(context, jsonFile)))
    }

    fun saveUv(context: Context, prep: PreparedHsv, res: UvResult, cfg: UvConfig): SavedReport {
        val dir = reportDir(context)
        val ts = stamp()
        val rawFile = File(dir, "uv_capture_$ts.jpg")
        val outFile = File(dir, "uv_result_$ts.jpg")
        val jsonFile = File(dir, "uv_report_$ts.json")
        saveJpeg(rawFile, prep.source)
        saveJpeg(outFile, res.overlay)

        val root = JSONObject()
            .put("timestamp", ts)
            .put("stage", "uv_coverage")
            .put("coverage_pct", res.coveragePct?.toDouble() ?: JSONObject.NULL)
            .put("passed", res.coveragePct != null && res.coveragePct >= cfg.passThreshold)
            .put("pass_threshold", cfg.passThreshold.toDouble())
            .put("hand_pixels", res.handPixels)
            .put("glow_pixels", res.glowPixels)
            .put(
                "calibration",
                JSONObject()
                    .put("h_min", cfg.hMin).put("h_max", cfg.hMax)
                    .put("s_min", cfg.sMin).put("s_max", cfg.sMax)
                    .put("v_min", cfg.vMin).put("v_max", cfg.vMax)
                    .put("hand_v_min", cfg.handVMin)
                    .put("hand_v_margin", cfg.handVMargin)
                    .put("hand_grow_px", cfg.handGrowPx)
            )
        jsonFile.writeText(root.toString(2), Charsets.UTF_8)

        return SavedReport(dir.absolutePath, arrayListOf(uriFor(context, outFile), uriFor(context, jsonFile)))
    }

    fun buildShareIntent(uris: ArrayList<Uri>, title: String): Intent {
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            putExtra(Intent.EXTRA_SUBJECT, title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(intent, "مشاركة التقرير")
    }
}
