package com.handinspection.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.slider.Slider
import com.google.android.material.tabs.TabLayout
import com.handinspection.app.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.content.res.ColorStateList
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: CalibrationStore
    private lateinit var wifiBinder: WifiBinder
    private lateinit var esp32: Esp32Client
    private lateinit var streamReader: MjpegStreamReader
    private lateinit var detector: YoloOnnxDetector

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var liveAiJob: Job? = null
    private var uvRecalcJob: Job? = null

    private var activeStage = 1
    private var uvReviewMode = false
    private var lastLoadedImage: Bitmap? = null
    private var lastStage1Result: Stage1Result? = null
    private var preparedUv: PreparedHsv? = null
    private var lastUvResult: UvResult? = null
    private var lastBeepMs = 0L
    private var toneGenerator: ToneGenerator? = null
    private var suppressSliderEvents = false

    private val pickModelLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) importModel(uri)
    }

    private val pickImageLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) inspectPickedImage(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        store = CalibrationStore(this)
        toneGenerator = runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85) }.getOrNull()

        wifiBinder = WifiBinder(this) { bound ->
            runOnUiThread {
                binding.txtWifiStatus.text = if (bound) {
                    "الشبكة: مرتبط بالواي فاي ✓"
                } else {
                    "الشبكة: غير مرتبط بواي فاي (اتصل بـ HandInspection_CAM)"
                }
            }
        }
        wifiBinder.start()

        esp32 = Esp32Client(wifiBinder).apply { baseUrl = store.espUrl }
        detector = YoloOnnxDetector(this)
        streamReader = MjpegStreamReader(
            wifiBinder = wifiBinder,
            onFrame = { bmp, fps ->
                runOnUiThread {
                    if (!uvReviewMode && liveAiJob == null) {
                        binding.txtPreviewPlaceholder.visibility = View.GONE
                        binding.imgPreview.setImageBitmap(bmp)
                    }
                    binding.txtStreamBadge.text = if (fps > 0.1f) {
                        String.format(Locale.US, "بث مباشر · %.1f FPS", fps)
                    } else {
                        "بث مباشر"
                    }
                }
            },
            onError = { msg ->
                runOnUiThread {
                    stopLiveAi()
                    updateStreamButton(false)
                    binding.txtStreamBadge.text = "البث متوقف"
                    toast(msg, Toast.LENGTH_LONG)
                }
            }
        )

        restoreUiState()
        bindListeners()
        autoLoadModel()
    }

    private fun restoreUiState() {
        binding.edtEspUrl.setText(store.espUrl)
        binding.edtStreamUrl.setText(store.streamUrl)
        binding.switchAutoLed.isChecked = store.autoLed
        binding.switchSound.isChecked = store.soundAlert

        val conf = ((store.confidence / 5) * 5).coerceIn(10, 90)
        binding.sliderConf.value = conf.toFloat()
        binding.txtConfLabel.text = "عتبة الثقة (Confidence): $conf%"

        applyUvConfigToSliders(store.loadUvConfig())
    }

    private fun bindListeners() {
        binding.btnToggleSettings.setOnClickListener {
            val show = binding.cardSettings.visibility != View.VISIBLE
            binding.cardSettings.visibility = if (show) View.VISIBLE else View.GONE
            if (!show) saveConnectionInputs()
        }

        binding.switchAutoLed.setOnCheckedChangeListener { _, isChecked ->
            store.autoLed = isChecked
        }
        binding.switchSound.setOnCheckedChangeListener { _, isChecked ->
            store.soundAlert = isChecked
        }

        binding.btnStreamToggle.setOnClickListener {
            saveConnectionInputs()
            if (streamReader.isRunning) {
                stopLiveAi()
                streamReader.stop()
                updateStreamButton(false)
                binding.txtStreamBadge.text = "البث متوقف"
            } else {
                uvReviewMode = false
                binding.txtStreamBadge.text = "جاري الاتصال..."
                updateStreamButton(true)
                streamReader.start(store.streamUrl)
            }
        }

        binding.btnPickImage.setOnClickListener {
            pickImageLauncher.launch(arrayOf("image/*"))
        }

        binding.btnLedWhite.setOnClickListener { sendLed("white") }
        binding.btnLedUv.setOnClickListener { sendLed("uv") }
        binding.btnLedOff.setOnClickListener { sendLed("off") }

        binding.btnResQvga.setOnClickListener { sendResolution("qvga") }
        binding.btnResVga.setOnClickListener { sendResolution("vga") }
        binding.btnResSvga.setOnClickListener { sendResolution("svga") }

        binding.tabStages.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                switchStage(tab.position + 1)
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })

        // Stage 1
        binding.btnImportModel.setOnClickListener {
            pickModelLauncher.launch(arrayOf("application/octet-stream", "*/*"))
        }
        binding.btnStage1Live.setOnClickListener { toggleLiveAi() }
        binding.btnStage1Snap.setOnClickListener { runSingleStage1() }
        binding.btnStage1Save.setOnClickListener { saveStage1Report() }
        binding.btnGoStage2.setOnClickListener {
            binding.tabStages.getTabAt(1)?.select()
        }
        binding.sliderConf.addOnChangeListener { _, value, _ ->
            val pct = value.toInt()
            store.confidence = pct
            binding.txtConfLabel.text = "عتبة الثقة (Confidence): $pct%"
        }

        // Stage 2
        binding.btnUvCapture.setOnClickListener { captureAndAnalyzeUv() }
        binding.btnUvResumeLive.setOnClickListener {
            uvReviewMode = false
            preparedUv = null
            lastUvResult = null
            binding.cardGlowMask.visibility = View.GONE
            binding.txtUvHeadline.text = "--.-%"
            binding.txtUvDetail.text = "تمت العودة للمعاينة الحية"
            if (!streamReader.isRunning) {
                binding.btnStreamToggle.performClick()
            }
        }
        binding.btnUvSave.setOnClickListener { saveUvReport() }
        binding.btnSaveCalib.setOnClickListener {
            store.saveUvConfig(readUvConfigFromSliders())
            toast("تم حفظ إعدادات المعايرة")
        }
        binding.btnResetCalib.setOnClickListener {
            val def = UvConfig()
            applyUvConfigToSliders(def)
            store.saveUvConfig(def)
            scheduleUvRecalc()
            toast("تمت استعادة القيم الافتراضية")
        }

        val sliderPairs: List<Pair<Slider, Pair<TextView, String>>> = listOf(
            binding.slHMin to (binding.lblHMin to "H Min: %d"),
            binding.slHMax to (binding.lblHMax to "H Max: %d"),
            binding.slSMin to (binding.lblSMin to "S Min: %d"),
            binding.slSMax to (binding.lblSMax to "S Max: %d"),
            binding.slVMin to (binding.lblVMin to "V Min: %d"),
            binding.slVMax to (binding.lblVMax to "V Max: %d"),
            binding.slHandV to (binding.lblHandV to "Hand V Min: %d"),
            binding.slHandMargin to (binding.lblHandMargin to "Hand Margin: %d"),
            binding.slHandGrow to (binding.lblHandGrow to "Hand Grow (px): %d"),
            binding.slPassThr to (binding.lblPassThr to "عتبة نجاح التعقيم: %d%%")
        )
        for ((slider, meta) in sliderPairs) {
            slider.addOnChangeListener { _, value, _ ->
                meta.first.text = String.format(Locale.US, meta.second, value.toInt())
                if (!suppressSliderEvents) scheduleUvRecalc()
            }
        }
    }

    private fun switchStage(stage: Int) {
        activeStage = stage
        if (stage == 1) {
            binding.panelStage1.visibility = View.VISIBLE
            binding.panelStage2.visibility = View.GONE
            uvReviewMode = false
            if (store.autoLed) sendLed("white", silent = true)
        } else {
            stopLiveAi()
            binding.panelStage1.visibility = View.GONE
            binding.panelStage2.visibility = View.VISIBLE
            if (store.autoLed) sendLed("uv", silent = true)
        }
    }

    private fun saveConnectionInputs() {
        val esp = binding.edtEspUrl.text?.toString()?.trim().orEmpty()
        val stream = binding.edtStreamUrl.text?.toString()?.trim().orEmpty()
        if (esp.isNotEmpty()) {
            store.espUrl = esp
            esp32.baseUrl = esp
        }
        if (stream.isNotEmpty()) {
            store.streamUrl = stream
        }
    }

    private fun updateStreamButton(running: Boolean) {
        binding.btnStreamToggle.text = if (running) "إيقاف البث" else "تشغيل البث"
        val color = ContextCompat.getColor(this, if (running) R.color.status_disease else R.color.primary_cyan)
        binding.btnStreamToggle.backgroundTintList = ColorStateList.valueOf(color)
    }

    private fun sendLed(mode: String, silent: Boolean = false) {
        saveConnectionInputs()
        scope.launch {
            val res = esp32.setLedMode(mode)
            if (res.ok) {
                binding.txtLedBadge.text = "LED: ${mode.uppercase(Locale.US)}"
                if (!silent) toast(res.message)
            } else if (!silent) {
                toast(res.message, Toast.LENGTH_LONG)
            }
        }
    }

    private fun sendResolution(size: String) {
        saveConnectionInputs()
        scope.launch {
            val res = esp32.setResolution(size)
            toast(res.message)
        }
    }

    private fun autoLoadModel() {
        binding.txtModelStatus.text = "جاري فحص النموذج..."
        scope.launch {
            val result = withContext(Dispatchers.IO) { detector.tryAutoLoad() }
            result.onSuccess { msg ->
                binding.txtModelStatus.text = "النموذج جاهز: $msg"
                binding.txtModelStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_healthy))
            }.onFailure {
                binding.txtModelStatus.text = "النموذج غير مدمج — اضغط الزر أدناه لاستيراد veritaderm.onnx مرة واحدة"
                binding.txtModelStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_warn))
            }
        }
    }

    private fun importModel(uri: Uri) {
        binding.txtModelStatus.text = "جاري نسخ وتحميل النموذج..."
        binding.btnImportModel.isEnabled = false
        scope.launch {
            val result = withContext(Dispatchers.IO) { detector.importAndLoad(uri) }
            binding.btnImportModel.isEnabled = true
            result.onSuccess { msg ->
                binding.txtModelStatus.text = "النموذج جاهز: $msg"
                binding.txtModelStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_healthy))
                toast("تم تحميل النموذج بنجاح")
            }.onFailure { err ->
                binding.txtModelStatus.text = "فشل تحميل النموذج: ${err.localizedMessage}"
                binding.txtModelStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_disease))
                toast("فشل تحميل النموذج: ${err.localizedMessage}", Toast.LENGTH_LONG)
            }
        }
    }

    private fun inspectPickedImage(uri: Uri) {
        scope.launch {
            val bmp = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            }
            if (bmp == null) {
                toast("تعذر قراءة الصورة")
                return@launch
            }
            stopLiveAi()
            lastLoadedImage = bmp
            binding.txtPreviewPlaceholder.visibility = View.GONE
            binding.imgPreview.setImageBitmap(bmp)
            if (activeStage == 1) {
                runStage1OnBitmap(bmp)
            } else {
                uvReviewMode = true
                runUvOnBitmap(bmp)
            }
        }
    }

    private fun toggleLiveAi() {
        if (liveAiJob != null) {
            stopLiveAi()
            return
        }
        if (!detector.isLoaded) {
            toast("يرجى استيراد نموذج veritaderm.onnx أولاً")
            return
        }
        if (!streamReader.isRunning) {
            binding.btnStreamToggle.performClick()
        }
        if (store.autoLed) sendLed("white", silent = true)

        binding.btnStage1Live.text = "إيقاف الفحص الحي"
        binding.btnStage1Live.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_disease))

        liveAiJob = scope.launch {
            var lastCount = -1L
            while (isActive) {
                val count = streamReader.getFrameCount()
                val frame = if (count != lastCount) streamReader.getLatestFrameCopy() else null
                if (frame != null) {
                    lastCount = count
                    val conf = binding.sliderConf.value / 100f
                    val res = withContext(Dispatchers.Default) { detector.detect(frame, conf) }
                    frame.recycle()
                    if (isActive && activeStage == 1) {
                        renderStage1Result(res)
                    }
                } else {
                    delay(120L)
                }
            }
        }
    }

    private fun stopLiveAi() {
        liveAiJob?.cancel()
        liveAiJob = null
        binding.btnStage1Live.text = "بدء الفحص الحي"
        binding.btnStage1Live.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_healthy))
    }

    private fun runSingleStage1() {
        if (!detector.isLoaded) {
            toast("يرجى استيراد نموذج veritaderm.onnx أولاً")
            return
        }
        val frame = streamReader.getLatestFrameCopy()
            ?: lastLoadedImage?.copy(Bitmap.Config.ARGB_8888, false)
        if (frame == null) {
            toast("شغّل البث أو اختر صورة أولاً")
            return
        }
        if (store.autoLed && streamReader.isRunning) sendLed("white", silent = true)
        stopLiveAi()
        runStage1OnBitmap(frame, recycleAfter = true)
    }

    private fun runStage1OnBitmap(frame: Bitmap, recycleAfter: Boolean = false) {
        binding.txtStage1Headline.text = "جاري الفحص..."
        scope.launch {
            val conf = binding.sliderConf.value / 100f
            val res = withContext(Dispatchers.Default) { detector.detect(frame, conf) }
            if (recycleAfter) frame.recycle()
            renderStage1Result(res)
        }
    }

    private fun renderStage1Result(res: Stage1Result) {
        lastStage1Result = res
        binding.txtPreviewPlaceholder.visibility = View.GONE
        binding.imgPreview.setImageBitmap(res.annotated)

        when (res.status) {
            "disease" -> {
                binding.cardStage1Result.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_disease_bg))
                binding.cardStage1Result.strokeColor = ContextCompat.getColor(this, R.color.status_disease)
                binding.txtStage1Headline.text = "تنبيه: ${res.arabicLabel}"
                binding.txtStage1Detail.text = String.format(
                    Locale.US,
                    "الثقة: %.1f%% · الزمن: %d ms · يُنصح بعدم متابعة التعقيم",
                    res.confidence * 100f,
                    res.inferenceMs
                )
                maybeBeep()
            }
            "healthy" -> {
                binding.cardStage1Result.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_healthy_bg))
                binding.cardStage1Result.strokeColor = ContextCompat.getColor(this, R.color.status_healthy)
                binding.txtStage1Headline.text = "سليم — يمكن المتابعة للتعقيم"
                binding.txtStage1Detail.text = String.format(
                    Locale.US,
                    "الثقة: %.1f%% · الزمن: %d ms · انقل اليد إلى القوس المفتوح",
                    res.confidence * 100f,
                    res.inferenceMs
                )
            }
            else -> {
                binding.cardStage1Result.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_idle_bg))
                binding.cardStage1Result.strokeColor = ContextCompat.getColor(this, R.color.status_idle)
                binding.txtStage1Headline.text = "لا يوجد كشف واضح"
                binding.txtStage1Detail.text = String.format(
                    Locale.US,
                    "ضع اليد بوضوح تحت الضوء الأبيض · الزمن: %d ms",
                    res.inferenceMs
                )
            }
        }
    }

    private fun maybeBeep() {
        if (!store.soundAlert) return
        val now = System.currentTimeMillis()
        if (now - lastBeepMs < 1800L) return
        lastBeepMs = now
        runCatching { toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP2, 220) }
    }

    private fun captureAndAnalyzeUv() {
        scope.launch {
            if (store.autoLed && streamReader.isRunning) {
                esp32.setLedMode("uv")
                binding.txtLedBadge.text = "LED: UV"
                // Wait a few fresh frames after turning on UV LED (matches FLUSH_FRAMES = 5)
                val startCount = streamReader.getFrameCount()
                val deadline = System.currentTimeMillis() + 1800L
                while (streamReader.getFrameCount() < startCount + 5 && System.currentTimeMillis() < deadline) {
                    delay(80L)
                }
            }
            val frame = streamReader.getLatestFrameCopy()
                ?: lastLoadedImage?.copy(Bitmap.Config.ARGB_8888, false)
            if (frame == null) {
                toast("شغّل البث أو اختر صورة أولاً")
                return@launch
            }
            uvReviewMode = true
            runUvOnBitmap(frame)
        }
    }

    private fun runUvOnBitmap(frame: Bitmap) {
        binding.txtUvHeadline.text = "..."
        binding.txtUvDetail.text = "جاري فصل اليد وحساب نسبة التغطية..."
        val cfg = readUvConfigFromSliders()
        scope.launch {
            val pair = withContext(Dispatchers.Default) {
                val prep = UvAnalyzer.prepare(frame)
                val res = UvAnalyzer.analyze(prep, cfg)
                prep to res
            }
            preparedUv = pair.first
            renderUvResult(pair.second, cfg)
        }
    }

    private fun scheduleUvRecalc() {
        val prep = preparedUv ?: return
        uvRecalcJob?.cancel()
        uvRecalcJob = scope.launch {
            delay(90L)
            val cfg = readUvConfigFromSliders()
            val res = withContext(Dispatchers.Default) { UvAnalyzer.analyze(prep, cfg) }
            if (isActive) renderUvResult(res, cfg)
        }
    }

    private fun renderUvResult(res: UvResult, cfg: UvConfig) {
        lastUvResult = res
        binding.txtPreviewPlaceholder.visibility = View.GONE
        binding.imgPreview.setImageBitmap(res.overlay)
        binding.cardGlowMask.visibility = View.VISIBLE
        binding.imgGlowMask.setImageBitmap(res.glowMask)

        val pct = res.coveragePct
        when {
            pct == null -> {
                binding.cardStage2Result.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_idle_bg))
                binding.cardStage2Result.strokeColor = ContextCompat.getColor(this, R.color.status_idle)
                binding.txtUvHeadline.text = "لا توجد يد"
                binding.txtUvDetail.text = "لم تُكتشف يد كافية داخل القبة — عدّل Hand V Min أو أعد الالتقاط"
            }
            pct >= cfg.passThreshold -> {
                binding.cardStage2Result.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_healthy_bg))
                binding.cardStage2Result.strokeColor = ContextCompat.getColor(this, R.color.status_healthy)
                binding.txtUvHeadline.text = String.format(Locale.US, "%.1f%%", pct)
                binding.txtUvDetail.text = String.format(
                    Locale.US,
                    "تعقيم ممتاز ✓ (العتبة %.0f%% · بكسلات اليد: %d)",
                    cfg.passThreshold,
                    res.handPixels
                )
            }
            else -> {
                binding.cardStage2Result.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_warn_bg))
                binding.cardStage2Result.strokeColor = ContextCompat.getColor(this, R.color.status_warn)
                binding.txtUvHeadline.text = String.format(Locale.US, "%.1f%%", pct)
                binding.txtUvDetail.text = String.format(
                    Locale.US,
                    "تعقيم غير كافٍ — أعد فرك اليد بالمعقم (المطلوب ≥ %.0f%%)",
                    cfg.passThreshold
                )
            }
        }
    }

    private fun readUvConfigFromSliders(): UvConfig = UvConfig(
        hMin = binding.slHMin.value.toInt(),
        hMax = binding.slHMax.value.toInt(),
        sMin = binding.slSMin.value.toInt(),
        sMax = binding.slSMax.value.toInt(),
        vMin = binding.slVMin.value.toInt(),
        vMax = binding.slVMax.value.toInt(),
        handVMin = binding.slHandV.value.toInt(),
        handVMargin = binding.slHandMargin.value.toInt(),
        handGrowPx = binding.slHandGrow.value.toInt(),
        passThreshold = binding.slPassThr.value
    )

    private fun applyUvConfigToSliders(cfg: UvConfig) {
        suppressSliderEvents = true
        binding.slHMin.value = cfg.hMin.toFloat()
        binding.slHMax.value = cfg.hMax.toFloat()
        binding.slSMin.value = cfg.sMin.toFloat()
        binding.slSMax.value = cfg.sMax.toFloat()
        binding.slVMin.value = cfg.vMin.toFloat()
        binding.slVMax.value = cfg.vMax.toFloat()
        binding.slHandV.value = cfg.handVMin.toFloat()
        binding.slHandMargin.value = cfg.handVMargin.toFloat()
        binding.slHandGrow.value = cfg.handGrowPx.toFloat()
        val thr = ((cfg.passThreshold.toInt() / 5) * 5).coerceIn(20, 100)
        binding.slPassThr.value = thr.toFloat()

        binding.lblHMin.text = "H Min: ${cfg.hMin}"
        binding.lblHMax.text = "H Max: ${cfg.hMax}"
        binding.lblSMin.text = "S Min: ${cfg.sMin}"
        binding.lblSMax.text = "S Max: ${cfg.sMax}"
        binding.lblVMin.text = "V Min: ${cfg.vMin}"
        binding.lblVMax.text = "V Max: ${cfg.vMax}"
        binding.lblHandV.text = "Hand V Min: ${cfg.handVMin}"
        binding.lblHandMargin.text = "Hand Margin: ${cfg.handVMargin}"
        binding.lblHandGrow.text = "Hand Grow (px): ${cfg.handGrowPx}"
        binding.lblPassThr.text = "عتبة نجاح التعقيم: $thr%"
        suppressSliderEvents = false
    }

    private fun saveStage1Report() {
        val res = lastStage1Result
        if (res == null) {
            toast("نفّذ فحصاً أولاً قبل الحفظ")
            return
        }
        scope.launch {
            val saved = runCatching { withContext(Dispatchers.IO) { ReportExporter.saveStage1(this@MainActivity, res) } }
            saved.onSuccess {
                toast("تم حفظ التقرير بنجاح")
                startActivity(ReportExporter.buildShareIntent(it.shareUris, "تقرير فحص الأمراض الجلدية"))
            }.onFailure {
                toast("تعذر حفظ التقرير: ${it.localizedMessage}", Toast.LENGTH_LONG)
            }
        }
    }

    private fun saveUvReport() {
        val prep = preparedUv
        val res = lastUvResult
        if (prep == null || res == null) {
            toast("التقط صورة UV وحلّلها أولاً")
            return
        }
        val cfg = readUvConfigFromSliders()
        scope.launch {
            val saved = runCatching { withContext(Dispatchers.IO) { ReportExporter.saveUv(this@MainActivity, prep, res, cfg) } }
            saved.onSuccess {
                toast("تم حفظ صور وتقرير الـ UV بنجاح")
                startActivity(ReportExporter.buildShareIntent(it.shareUris, "تقرير قياس التعقيم UV"))
            }.onFailure {
                toast("تعذر حفظ التقرير: ${it.localizedMessage}", Toast.LENGTH_LONG)
            }
        }
    }

    private fun toast(msg: String, duration: Int = Toast.LENGTH_SHORT) {
        Toast.makeText(this, msg, duration).show()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopLiveAi()
        streamReader.stop()
        wifiBinder.stop()
        detector.close()
        runCatching { toneGenerator?.release() }
        scope.cancel()
    }
}
