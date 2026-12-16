package com.handinspection.app

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.transition.TransitionManager
import android.view.Surface
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private enum class PickTarget { AUTO, STAGE1, STAGE2_UV }

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: CalibrationStore
    private lateinit var esp32: Esp32Client
    private lateinit var detector: YoloOnnxDetector
    private lateinit var mjpegReader: MjpegStreamReader
    private lateinit var phoneCamera: PhoneCameraReader

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var liveAiJob: Job? = null
    private var uvRecalcJob: Job? = null
    private var toneGenerator: ToneGenerator? = null
    private var lastBeepMs = 0L

    private var suppressSliderEvents = false
    private var suppressSourceEvents = false
    private var suppressTabEvents = false
    private var pendingPickTarget = PickTarget.AUTO

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startPhoneCamera()
            } else {
                AppSession.isCameraWanted = false
                updateStreamButton(false)
                toast("يلزم منح صلاحية الكاميرا لتشغيل كاميرا الهاتف", Toast.LENGTH_LONG)
            }
        }

    private val pickModelLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) importModel(uri)
        }

    private val pickImageLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) inspectPickedImage(uri, pendingPickTarget)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()

        store = CalibrationStore(this)
        AppSession.ensureInit(this, store)
        val wifiBinder = requireNotNull(AppSession.wifiBinder)
        esp32 = requireNotNull(AppSession.esp32)
        detector = requireNotNull(AppSession.detector)
        toneGenerator = runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85) }.getOrNull()

        mjpegReader = MjpegStreamReader(
            wifiBinder = wifiBinder,
            onFrame = { bmp, fps -> handleIncomingFrame(CameraSource.ESP32, bmp, fps) },
            onError = { msg ->
                runOnUiThread {
                    if (AppSession.cameraSource == CameraSource.ESP32) {
                        stopLiveAi()
                        AppSession.isCameraWanted = false
                        updateStreamButton(false)
                        binding.txtStreamBadge.text = "متوقف"
                        toast(msg, Toast.LENGTH_LONG)
                    }
                }
            }
        )

        phoneCamera = PhoneCameraReader(
            context = this,
            onFrame = { bmp, fps -> handleIncomingFrame(CameraSource.PHONE, bmp, fps) },
            onError = { msg ->
                runOnUiThread {
                    if (AppSession.cameraSource == CameraSource.PHONE) {
                        stopLiveAi()
                        AppSession.isCameraWanted = false
                        updateStreamButton(false)
                        binding.txtStreamBadge.text = "متوقف"
                        toast(msg, Toast.LENGTH_LONG)
                    }
                }
            }
        )

        AppSession.setWifiListener { bound ->
            runOnUiThread { updateHeaderSubtitle(bound) }
        }

        restoreUiState()
        bindListeners()
        initModelOnce()

        // Resume active camera seamlessly after rotation or tablet resize
        if (AppSession.isCameraWanted && !AppSession.uvReviewMode) {
            startActiveCamera()
            if (AppSession.isLiveAiWanted && AppSession.activeStage == 1 && detector.isLoaded) {
                startLiveAiLoop()
            }
        }
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }
    }

    private fun updateHeaderSubtitle(wifiBound: Boolean) {
        binding.txtWifiStatus.text = when {
            AppSession.cameraSource == CameraSource.PHONE -> "المصدر: كاميرا الهاتف (يعمل دون واي فاي)"
            wifiBound -> "ESP32-CAM · مرتبط بالواي فاي ✓"
            else -> "ESP32-CAM · اتصل بشبكة HandInspection_CAM"
        }
    }

    private fun restoreUiState() {
        binding.edtEspUrl.setText(store.espUrl)
        binding.edtStreamUrl.setText(store.streamUrl)
        binding.switchAutoLed.isChecked = store.autoLed
        binding.switchSound.isChecked = store.soundAlert
        binding.txtLedBadge.text = "LED: ${AppSession.currentLedMode}"

        val conf = ((store.confidence / 5) * 5).coerceIn(10, 90)
        binding.sliderConf.value = conf.toFloat()
        binding.txtConfLabel.text = "عتبة الثقة (Confidence): $conf%"

        applyUvConfigToSliders(store.loadUvConfig())

        suppressSourceEvents = true
        binding.toggleSource.check(
            if (AppSession.cameraSource == CameraSource.PHONE) R.id.btnSourcePhone else R.id.btnSourceEsp
        )
        suppressSourceEvents = false
        updateSourceUi()

        binding.cardSettings.visibility = if (AppSession.settingsExpanded) View.VISIBLE else View.GONE
        updateCalibVisibility(animate = false)

        suppressTabEvents = true
        binding.tabStages.getTabAt(AppSession.activeStage - 1)?.select()
        suppressTabEvents = false
        applyStageVisibility(AppSession.activeStage)

        renderModelStatus()

        val s1 = AppSession.lastStage1Result
        if (s1 != null) renderStage1Result(s1, showOnPreview = AppSession.activeStage == 1)

        val uv = AppSession.lastUvResult
        if (uv != null) {
            renderUvResult(uv, readUvConfigFromSliders(), showOnPreview = AppSession.activeStage == 2 && AppSession.uvReviewMode)
        } else if (s1 == null && AppSession.lastLoadedImage != null) {
            binding.txtPreviewPlaceholder.visibility = View.GONE
            binding.imgPreview.setImageBitmap(AppSession.lastLoadedImage)
        }

        updateStreamButton(false)
        updateTorchButton()
    }

    private fun bindListeners() {
        binding.btnToggleSettings.setOnClickListener {
            TransitionManager.beginDelayedTransition(binding.contentContainer)
            AppSession.settingsExpanded = !AppSession.settingsExpanded
            binding.cardSettings.visibility = if (AppSession.settingsExpanded) View.VISIBLE else View.GONE
            if (!AppSession.settingsExpanded) saveConnectionInputs()
        }

        binding.switchAutoLed.setOnCheckedChangeListener { _, isChecked -> store.autoLed = isChecked }
        binding.switchSound.setOnCheckedChangeListener { _, isChecked -> store.soundAlert = isChecked }

        binding.toggleSource.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || suppressSourceEvents) return@addOnButtonCheckedListener
            val target = if (checkedId == R.id.btnSourcePhone) CameraSource.PHONE else CameraSource.ESP32
            if (target != AppSession.cameraSource) {
                switchCameraSource(target)
            }
        }

        binding.btnStreamToggle.setOnClickListener {
            saveConnectionInputs()
            if (isActiveCameraRunning()) {
                stopAllCameras(clearWanted = true)
            } else {
                AppSession.uvReviewMode = false
                AppSession.uvShowRaw = false
                AppSession.isCameraWanted = true
                startActiveCamera()
            }
        }

        binding.btnFlipCamera.setOnClickListener {
            AppSession.useFrontCamera = !AppSession.useFrontCamera
            AppSession.torchOn = false
            updateTorchButton()
            if (phoneCamera.isRunning) {
                startPhoneCamera()
            } else {
                toast(if (AppSession.useFrontCamera) "تم اختيار الكاميرا الأمامية" else "تم اختيار الكاميرا الخلفية")
            }
        }

        binding.btnTorch.setOnClickListener {
            if (!phoneCamera.isRunning) {
                toast("شغّل كاميرا الهاتف الخلفية أولاً")
                return@setOnClickListener
            }
            if (AppSession.useFrontCamera) {
                toast("الفلاش غير متوفر في الكاميرا الأمامية")
                return@setOnClickListener
            }
            val next = !AppSession.torchOn
            if (phoneCamera.setTorch(next)) {
                AppSession.torchOn = next
                updateTorchButton()
            } else {
                toast("لا يتوفر فلاش في هذا الجهاز")
            }
        }

        binding.btnPickImage.setOnClickListener { launchImagePicker(PickTarget.AUTO) }
        binding.btnStage1PickPhoto.setOnClickListener { launchImagePicker(PickTarget.STAGE1) }
        binding.btnUvPickPhoto.setOnClickListener { launchImagePicker(PickTarget.STAGE2_UV) }

        binding.btnLedWhite.setOnClickListener { sendLed("white") }
        binding.btnLedUv.setOnClickListener { sendLed("uv") }
        binding.btnLedOff.setOnClickListener { sendLed("off") }

        binding.btnResQvga.setOnClickListener { sendResolution("qvga") }
        binding.btnResVga.setOnClickListener { sendResolution("vga") }
        binding.btnResSvga.setOnClickListener { sendResolution("svga") }

        // 3-step indicator clicks
        binding.step1Badge.setOnClickListener { binding.tabStages.getTabAt(0)?.select() }
        binding.step2Badge.setOnClickListener { showSanitizeGuideDialog() }
        binding.step3Badge.setOnClickListener { binding.tabStages.getTabAt(1)?.select() }

        binding.tabStages.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                if (suppressTabEvents) return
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
        binding.btnGoStage2.setOnClickListener { showSanitizeGuideDialog() }
        binding.sliderConf.addOnChangeListener { _, value, _ ->
            val pct = value.toInt()
            store.confidence = pct
            binding.txtConfLabel.text = "عتبة الثقة (Confidence): $pct%"
        }

        // Stage 2
        binding.btnUvCapture.setOnClickListener { captureAndAnalyzeUv() }
        binding.btnUvResumeLive.setOnClickListener {
            AppSession.uvReviewMode = false
            AppSession.uvShowRaw = false
            AppSession.preparedUv = null
            AppSession.lastUvResult = null
            binding.cardGlowMask.visibility = View.GONE
            binding.btnUvCompare.visibility = View.GONE
            binding.txtUvHeadline.text = "--.-%"
            binding.progressUv.setProgressCompat(0, true)
            binding.txtUvDetail.text = "تمت العودة للمعاينة الحية"
            if (!isActiveCameraRunning()) {
                AppSession.isCameraWanted = true
                startActiveCamera()
            }
        }
        binding.btnUvCompare.setOnClickListener {
            val prep = AppSession.preparedUv ?: return@setOnClickListener
            val res = AppSession.lastUvResult ?: return@setOnClickListener
            AppSession.uvShowRaw = !AppSession.uvShowRaw
            binding.imgPreview.setImageBitmap(if (AppSession.uvShowRaw) prep.source else res.overlay)
            binding.btnUvCompare.text = if (AppSession.uvShowRaw) "عرض النتيجة" else "عرض الأصل"
        }
        binding.btnUvSave.setOnClickListener { saveUvReport() }

        binding.btnToggleCalib.setOnClickListener {
            AppSession.calibExpanded = !AppSession.calibExpanded
            updateCalibVisibility(animate = true)
        }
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

    private fun switchCameraSource(target: CameraSource) {
        val wasRunning = isActiveCameraRunning()
        stopAllCameras(clearWanted = !wasRunning)
        AppSession.cameraSource = target
        store.cameraSource = target.key
        updateSourceUi()
        if (wasRunning && !AppSession.uvReviewMode) {
            AppSession.isCameraWanted = true
            startActiveCamera()
        }
    }

    private fun updateSourceUi() {
        val isPhone = AppSession.cameraSource == CameraSource.PHONE
        binding.rowPhoneControls.visibility = if (isPhone) View.VISIBLE else View.GONE
        binding.rowLedControls.alpha = if (isPhone) 0.72f else 1.0f
        binding.txtLedBadge.visibility = if (isPhone) View.GONE else View.VISIBLE
        binding.txtPreviewPlaceholder.text = if (isPhone) {
            "وضع كاميرا الهاتف جاهز\nاضغط «تشغيل الكاميرا» أو افحص صورة من المعرض"
        } else {
            "اتصل بشبكة HandInspection_CAM\nثم اضغط «تشغيل الكاميرا» أو افحص صورة من المعرض"
        }
        updateHeaderSubtitle(AppSession.wifiBound)
    }

    private fun updateCalibVisibility(animate: Boolean) {
        if (animate) TransitionManager.beginDelayedTransition(binding.contentContainer)
        binding.panelCalibBody.visibility = if (AppSession.calibExpanded) View.VISIBLE else View.GONE
        binding.btnToggleCalib.text = if (AppSession.calibExpanded) {
            "معايرة HSV المتقدمة (إخفاء ▴)"
        } else {
            "معايرة HSV المتقدمة (إظهار ▾)"
        }
    }

    private fun showSanitizeGuideDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("الخطوة 2: تعقيم اليدين")
            .setMessage(
                "انقل يديك إلى القوس المفتوح ورشّ المعقّم الفلوري، ثم افركهما جيداً لمدة 20 ثانية " +
                    "(بما في ذلك بين الأصابع والأظافر)، وبعدها أعدهما إلى غرفة الفحص تحت ضوء الـ UV."
            )
            .setPositiveButton("انتهيت — قياس الـ UV") { _, _ ->
                binding.tabStages.getTabAt(1)?.select()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun isActiveCameraRunning(): Boolean =
        mjpegReader.isRunning || phoneCamera.isRunning

    private fun getLatestFrameCopy(): Bitmap? =
        if (AppSession.cameraSource == CameraSource.PHONE) {
            phoneCamera.getLatestFrameCopy()
        } else {
            mjpegReader.getLatestFrameCopy()
        }

    private fun getActiveFrameCount(): Long =
        if (AppSession.cameraSource == CameraSource.PHONE) {
            phoneCamera.getFrameCount()
        } else {
            mjpegReader.getFrameCount()
        }

    private fun startActiveCamera() {
        if (AppSession.cameraSource == CameraSource.PHONE) {
            mjpegReader.stop()
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) {
                startPhoneCamera()
            } else {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        } else {
            phoneCamera.stop()
            saveConnectionInputs()
            binding.txtStreamBadge.text = "جاري الاتصال بـ ESP32..."
            updateStreamButton(true)
            mjpegReader.start(store.streamUrl)
        }
    }

    private fun startPhoneCamera() {
        val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay?.rotation ?: Surface.ROTATION_0
        }
        binding.txtStreamBadge.text = "جاري فتح الكاميرا..."
        updateStreamButton(true)
        phoneCamera.start(
            lifecycleOwner = this,
            useFront = AppSession.useFrontCamera,
            targetRotation = rotation,
            enableTorch = AppSession.torchOn
        ) { hasFlash ->
            if (!hasFlash && AppSession.torchOn) {
                AppSession.torchOn = false
                updateTorchButton()
            }
        }
    }

    private fun stopAllCameras(clearWanted: Boolean) {
        stopLiveAi(clearWanted = clearWanted)
        mjpegReader.stop()
        phoneCamera.stop()
        if (clearWanted) AppSession.isCameraWanted = false
        AppSession.torchOn = false
        updateTorchButton()
        updateStreamButton(false)
        binding.txtStreamBadge.text = "متوقف"
    }

    private fun handleIncomingFrame(source: CameraSource, bmp: Bitmap, fps: Float) {
        if (source != AppSession.cameraSource) return
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (!AppSession.uvReviewMode && liveAiJob == null) {
                binding.txtPreviewPlaceholder.visibility = View.GONE
                binding.imgPreview.setImageBitmap(bmp)
            }
            val prefix = if (source == CameraSource.PHONE) "كاميرا الهاتف" else "ESP32"
            binding.txtStreamBadge.text = if (fps > 0.1f) {
                String.format(Locale.US, "%s · %.0f FPS", prefix, fps)
            } else {
                "$prefix · مباشر"
            }
        }
    }

    private fun updateStreamButton(running: Boolean) {
        binding.btnStreamToggle.text = if (running) "إيقاف الكاميرا" else "تشغيل الكاميرا"
        binding.btnStreamToggle.setIconResource(if (running) R.drawable.ic_stop else R.drawable.ic_play)
        val color = ContextCompat.getColor(this, if (running) R.color.status_disease else R.color.primary_cyan)
        binding.btnStreamToggle.backgroundTintList = ColorStateList.valueOf(color)
    }

    private fun updateTorchButton() {
        binding.btnTorch.text = if (AppSession.torchOn) "فلاش الهاتف: تشغيل" else "فلاش الهاتف: إيقاف"
        val tint = if (AppSession.torchOn) R.color.status_warn else R.color.text_secondary
        binding.btnTorch.setTextColor(ContextCompat.getColor(this, tint))
    }

    private fun switchStage(stage: Int) {
        AppSession.activeStage = stage
        applyStageVisibility(stage)
        val autoEspLed = store.autoLed && AppSession.cameraSource == CameraSource.ESP32
        if (stage == 1) {
            AppSession.uvReviewMode = false
            AppSession.uvShowRaw = false
            if (autoEspLed) sendLed("white", silent = true)
            val s1 = AppSession.lastStage1Result
            if (s1 != null && !isActiveCameraRunning()) {
                binding.imgPreview.setImageBitmap(s1.annotated)
            }
        } else {
            stopLiveAi(clearWanted = true)
            if (autoEspLed) sendLed("uv", silent = true)
            val uv = AppSession.lastUvResult
            if (uv != null && AppSession.uvReviewMode) {
                binding.imgPreview.setImageBitmap(uv.overlay)
            }
        }
    }

    private fun applyStageVisibility(stage: Int) {
        binding.panelStage1.visibility = if (stage == 1) View.VISIBLE else View.GONE
        binding.panelStage2.visibility = if (stage == 2) View.VISIBLE else View.GONE
        updateStepBadges(stage)
    }

    private fun updateStepBadges(stage: Int) {
        val uvPassed = (AppSession.lastUvResult?.coveragePct ?: -1f) >= readUvConfigFromSliders().passThreshold
        if (stage == 1) {
            binding.step1Badge.setBackgroundResource(
                if (AppSession.stage1Passed) R.drawable.bg_step_done else R.drawable.bg_step_active
            )
            binding.step1Badge.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            binding.step2Badge.setBackgroundResource(R.drawable.bg_step_idle)
            binding.step2Badge.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
            binding.step3Badge.setBackgroundResource(R.drawable.bg_step_idle)
            binding.step3Badge.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
        } else {
            binding.step1Badge.setBackgroundResource(
                if (AppSession.stage1Passed) R.drawable.bg_step_done else R.drawable.bg_step_idle
            )
            binding.step1Badge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.step2Badge.setBackgroundResource(R.drawable.bg_step_done)
            binding.step2Badge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.step3Badge.setBackgroundResource(
                if (uvPassed) R.drawable.bg_step_done else R.drawable.bg_step_active_uv
            )
            binding.step3Badge.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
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

    private fun sendLed(mode: String, silent: Boolean = false) {
        saveConnectionInputs()
        scope.launch {
            val res = esp32.setLedMode(mode)
            if (res.ok) {
                AppSession.currentLedMode = mode.uppercase(Locale.US)
                binding.txtLedBadge.text = "LED: ${AppSession.currentLedMode}"
                if (!silent) toast(res.message)
            } else if (!silent) {
                toast(res.message, Toast.LENGTH_LONG)
            }
        }
    }

    private fun sendResolution(size: String) {
        saveConnectionInputs()
        scope.launch { toast(esp32.setResolution(size).message) }
    }

    private fun initModelOnce() {
        if (detector.isLoaded || AppSession.modelInitStarted) {
            renderModelStatus()
            return
        }
        AppSession.modelInitStarted = true
        AppSession.modelStatusState = 0
        AppSession.modelStatusText = "جاري فحص النموذج..."
        renderModelStatus()
        scope.launch {
            val result = withContext(Dispatchers.IO) { detector.tryAutoLoad() }
            result.onSuccess { msg ->
                AppSession.modelStatusState = 1
                AppSession.modelStatusText = "النموذج جاهز: $msg"
            }.onFailure {
                AppSession.modelStatusState = 2
                AppSession.modelStatusText = "النموذج غير محمّل — اضغط الزر أدناه لاستيراد veritaderm.onnx مرة واحدة"
            }
            if (!isFinishing && !isDestroyed) renderModelStatus()
        }
    }

    private fun renderModelStatus() {
        binding.txtModelStatus.text = AppSession.modelStatusText
        val colorRes = when (AppSession.modelStatusState) {
            1 -> R.color.status_healthy
            2 -> R.color.status_warn
            3 -> R.color.status_disease
            else -> R.color.text_secondary
        }
        binding.txtModelStatus.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    private fun importModel(uri: Uri) {
        AppSession.modelStatusState = 0
        AppSession.modelStatusText = "جاري نسخ وتحميل النموذج..."
        renderModelStatus()
        binding.btnImportModel.isEnabled = false
        scope.launch {
            val result = withContext(Dispatchers.IO) { detector.importAndLoad(uri) }
            binding.btnImportModel.isEnabled = true
            result.onSuccess { msg ->
                AppSession.modelStatusState = 1
                AppSession.modelStatusText = "النموذج جاهز: $msg"
                toast("تم تحميل النموذج بنجاح")
            }.onFailure { err ->
                AppSession.modelStatusState = 3
                AppSession.modelStatusText = "فشل تحميل النموذج: ${err.localizedMessage}"
                toast("فشل تحميل النموذج: ${err.localizedMessage}", Toast.LENGTH_LONG)
            }
            renderModelStatus()
        }
    }

    private fun launchImagePicker(target: PickTarget) {
        pendingPickTarget = target
        pickImageLauncher.launch(arrayOf("image/*"))
    }

    private fun decodeGalleryBitmap(uri: Uri): Bitmap? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val src = ImageDecoder.createSource(contentResolver, uri)
                ImageDecoder.decodeBitmap(src) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.isMutableRequired = false
                }
            } else {
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            }
        }.getOrNull()
    }

    private fun inspectPickedImage(uri: Uri, target: PickTarget) {
        scope.launch {
            val bmp = withContext(Dispatchers.IO) { decodeGalleryBitmap(uri) }
            if (bmp == null) {
                toast("تعذر قراءة الصورة")
                return@launch
            }
            stopLiveAi(clearWanted = true)
            AppSession.lastLoadedImage = bmp
            binding.txtPreviewPlaceholder.visibility = View.GONE

            val effectiveStage = when (target) {
                PickTarget.STAGE1 -> 1
                PickTarget.STAGE2_UV -> 2
                PickTarget.AUTO -> AppSession.activeStage
            }
            if (effectiveStage != AppSession.activeStage) {
                suppressTabEvents = true
                binding.tabStages.getTabAt(effectiveStage - 1)?.select()
                suppressTabEvents = false
                AppSession.activeStage = effectiveStage
                applyStageVisibility(effectiveStage)
            }

            if (effectiveStage == 1) {
                AppSession.uvReviewMode = false
                binding.imgPreview.setImageBitmap(bmp)
                binding.txtStreamBadge.text = "صورة من المعرض"
                if (detector.isLoaded) {
                    runStage1OnBitmap(bmp)
                } else {
                    toast("تم عرض الصورة — استورد نموذج veritaderm.onnx لبدء الفحص")
                }
            } else {
                AppSession.uvReviewMode = true
                AppSession.uvShowRaw = false
                binding.imgPreview.setImageBitmap(bmp)
                binding.txtStreamBadge.text = "فحص UV · صورة"
                runUvOnBitmap(bmp)
            }
        }
    }

    private fun toggleLiveAi() {
        if (liveAiJob != null) {
            stopLiveAi(clearWanted = true)
            return
        }
        if (!detector.isLoaded) {
            toast("يرجى استيراد نموذج veritaderm.onnx أولاً")
            return
        }
        if (!isActiveCameraRunning()) {
            AppSession.uvReviewMode = false
            AppSession.isCameraWanted = true
            startActiveCamera()
        }
        if (store.autoLed && AppSession.cameraSource == CameraSource.ESP32) {
            sendLed("white", silent = true)
        }
        AppSession.isLiveAiWanted = true
        startLiveAiLoop()
    }

    private fun startLiveAiLoop() {
        liveAiJob?.cancel()
        binding.btnStage1Live.text = "إيقاف الفحص الحي"
        binding.btnStage1Live.setIconResource(R.drawable.ic_stop)
        binding.btnStage1Live.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_disease))

        liveAiJob = scope.launch {
            var lastCount = -1L
            while (isActive) {
                val count = getActiveFrameCount()
                val frame = if (count != lastCount) getLatestFrameCopy() else null
                if (frame != null) {
                    lastCount = count
                    val conf = binding.sliderConf.value / 100f
                    val res = withContext(Dispatchers.Default) { detector.detect(frame, conf) }
                    frame.recycle()
                    if (isActive && AppSession.activeStage == 1) {
                        renderStage1Result(res, showOnPreview = true)
                    }
                } else {
                    delay(100L)
                }
            }
        }
    }

    private fun stopLiveAi(clearWanted: Boolean = true) {
        liveAiJob?.cancel()
        liveAiJob = null
        if (clearWanted) AppSession.isLiveAiWanted = false
        binding.btnStage1Live.text = "بدء الفحص الحي"
        binding.btnStage1Live.setIconResource(R.drawable.ic_play)
        binding.btnStage1Live.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_healthy))
    }

    private fun runSingleStage1() {
        if (!detector.isLoaded) {
            toast("يرجى استيراد نموذج veritaderm.onnx أولاً")
            return
        }
        val frame = getLatestFrameCopy()
            ?: AppSession.lastLoadedImage?.copy(Bitmap.Config.ARGB_8888, false)
        if (frame == null) {
            toast("شغّل الكاميرا أو اختر صورة أولاً")
            return
        }
        if (store.autoLed && AppSession.cameraSource == CameraSource.ESP32 && mjpegReader.isRunning) {
            sendLed("white", silent = true)
        }
        stopLiveAi(clearWanted = true)
        runStage1OnBitmap(frame, recycleAfter = true)
    }

    private fun runStage1OnBitmap(frame: Bitmap, recycleAfter: Boolean = false) {
        binding.txtStage1Headline.text = "جاري الفحص..."
        scope.launch {
            val conf = binding.sliderConf.value / 100f
            val res = withContext(Dispatchers.Default) { detector.detect(frame, conf) }
            if (recycleAfter) frame.recycle()
            renderStage1Result(res, showOnPreview = true)
        }
    }

    private fun renderStage1Result(res: Stage1Result, showOnPreview: Boolean) {
        AppSession.lastStage1Result = res
        AppSession.stage1Passed = res.status == "healthy"
        if (showOnPreview) {
            binding.txtPreviewPlaceholder.visibility = View.GONE
            binding.imgPreview.setImageBitmap(res.annotated)
        }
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
                    "الثقة: %.1f%% · الزمن: %d ms · انقل اليد للتعقيم",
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
                    "ضع اليد بوضوح في مجال الكاميرا · الزمن: %d ms",
                    res.inferenceMs
                )
            }
        }
        updateStepBadges(AppSession.activeStage)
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
            if (store.autoLed && AppSession.cameraSource == CameraSource.ESP32 && mjpegReader.isRunning) {
                esp32.setLedMode("uv")
                AppSession.currentLedMode = "UV"
                binding.txtLedBadge.text = "LED: UV"
                val startCount = getActiveFrameCount()
                val deadline = System.currentTimeMillis() + 1800L
                while (getActiveFrameCount() < startCount + 5 && System.currentTimeMillis() < deadline) {
                    delay(80L)
                }
            }
            val frame = getLatestFrameCopy()
                ?: AppSession.lastLoadedImage?.copy(Bitmap.Config.ARGB_8888, false)
            if (frame == null) {
                toast("شغّل الكاميرا أو اضغط «فحص صورة تعقيم (UV) من المعرض»")
                return@launch
            }
            AppSession.uvReviewMode = true
            AppSession.uvShowRaw = false
            binding.txtStreamBadge.text = "فحص UV · لقطة"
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
            AppSession.preparedUv = pair.first
            renderUvResult(pair.second, cfg, showOnPreview = true)
        }
    }

    private fun scheduleUvRecalc() {
        val prep = AppSession.preparedUv ?: return
        uvRecalcJob?.cancel()
        uvRecalcJob = scope.launch {
            delay(80L)
            val cfg = readUvConfigFromSliders()
            val res = withContext(Dispatchers.Default) { UvAnalyzer.analyze(prep, cfg) }
            if (isActive) renderUvResult(res, cfg, showOnPreview = true)
        }
    }

    private fun renderUvResult(res: UvResult, cfg: UvConfig, showOnPreview: Boolean) {
        AppSession.lastUvResult = res
        val prep = AppSession.preparedUv
        if (showOnPreview) {
            binding.txtPreviewPlaceholder.visibility = View.GONE
            binding.imgPreview.setImageBitmap(if (AppSession.uvShowRaw && prep != null) prep.source else res.overlay)
        }
        binding.cardGlowMask.visibility = View.VISIBLE
        binding.imgGlowMask.setImageBitmap(res.glowMask)
        binding.btnUvCompare.visibility = if (prep != null) View.VISIBLE else View.GONE
        binding.btnUvCompare.text = if (AppSession.uvShowRaw) "عرض النتيجة" else "عرض الأصل"

        val pct = res.coveragePct
        when {
            pct == null -> {
                binding.cardStage2Result.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_idle_bg))
                binding.cardStage2Result.strokeColor = ContextCompat.getColor(this, R.color.status_idle)
                binding.progressUv.setIndicatorColor(ContextCompat.getColor(this, R.color.status_idle))
                binding.progressUv.setProgressCompat(0, true)
                binding.txtUvHeadline.text = "لا توجد يد"
                binding.txtUvDetail.text = "افتح «معايرة HSV المتقدمة» وخفّض Hand V Min أو أعد الالتقاط"
            }
            pct >= cfg.passThreshold -> {
                binding.cardStage2Result.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_healthy_bg))
                binding.cardStage2Result.strokeColor = ContextCompat.getColor(this, R.color.status_healthy)
                binding.progressUv.setIndicatorColor(ContextCompat.getColor(this, R.color.status_healthy))
                binding.progressUv.setProgressCompat(pct.roundToInt().coerceIn(0, 100), true)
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
                binding.progressUv.setIndicatorColor(ContextCompat.getColor(this, R.color.status_warn))
                binding.progressUv.setProgressCompat(pct.roundToInt().coerceIn(0, 100), true)
                binding.txtUvHeadline.text = String.format(Locale.US, "%.1f%%", pct)
                binding.txtUvDetail.text = String.format(
                    Locale.US,
                    "تعقيم غير كافٍ — أعد فرك اليد بالمعقم (المطلوب ≥ %.0f%%)",
                    cfg.passThreshold
                )
            }
        }
        updateStepBadges(AppSession.activeStage)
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
        val res = AppSession.lastStage1Result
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
        val prep = AppSession.preparedUv
        val res = AppSession.lastUvResult
        if (prep == null || res == null) {
            toast("التقط صورة UV أو اختر صورة من المعرض وحلّلها أولاً")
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
        AppSession.setWifiListener(null)
        liveAiJob?.cancel()
        uvRecalcJob?.cancel()
        mjpegReader.stop()
        phoneCamera.release()
        runCatching { toneGenerator?.release() }
        scope.cancel()
        // Keep AppSession.detector alive across rotations (only release if user closes app completely)
        if (isFinishing) {
            AppSession.isCameraWanted = false
            AppSession.isLiveAiWanted = false
        }
    }
}
