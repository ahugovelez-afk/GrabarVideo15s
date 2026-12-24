package com.ahugovelez.grabarvideo15s

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private val permRequestCode = 2001

    private lateinit var ivPreview: ImageView
    private lateinit var tvPreviewHint: TextView
    private lateinit var tvRotationLabel: TextView
    private lateinit var cbAutoBrightness: CheckBox
    private lateinit var cbTimestamp: CheckBox
    private lateinit var cbStatusLine: CheckBox
    private lateinit var spAudioInput: Spinner
    private lateinit var spTsAlign: Spinner
    private lateinit var spTsSize: Spinner

    private lateinit var tvIpUrl: TextView
    private lateinit var tvStatus: TextView
    private lateinit var spResolution: Spinner
    private lateinit var spFps: Spinner
    private lateinit var spIso: Spinner

    private lateinit var cbManualIso: CheckBox
    private lateinit var tvManualIsoLabel: TextView
    private lateinit var sbManualIso: SeekBar

    private lateinit var cbManualExposure: CheckBox
    private lateinit var tvManualExposureLabel: TextView
    private lateinit var sbManualExposure: SeekBar

    private lateinit var cbManualFrameDuration: CheckBox
    private lateinit var tvManualFrameDurationLabel: TextView
    private lateinit var sbManualFrameDuration: SeekBar

    private lateinit var tvExposureLabel: TextView
    private lateinit var sbExposure: SeekBar
    private lateinit var tvQualityLabel: TextView
    private lateinit var sbQuality: SeekBar

    private val uiHandler = Handler(Looper.getMainLooper())
    private var resolutionOptions = listOf(
        Pair(640, 480),
        Pair(800, 480),
        Pair(1280, 720),
        Pair(1920, 1080)
    )
    private val fpsOptions = listOf(15, 24, 30)
    private var isoOptions = listOf("auto", "100", "200", "400", "800", "1600")

    private var minIso = 100
    private var maxIso = 1600
    private var minExpMs = 0.1f
    private var maxExpMs = 200.0f
    private var minFdMs = 16.6f
    private var maxFdMs = 500.0f

    private var minExp = -12
    private var maxExp = 12

    private val statusRefresher = object : Runnable {
        override fun run() {
            tvIpUrl.text = "Stream JPG: ${CameraRecorderService.currentIpUrl.get()}"
            val auto = CameraRecorderService.autoBrightnessInfo.get()
            val audio = CameraRecorderService.audioInputInfo.get()
            tvStatus.text = "Estado: ${CameraRecorderService.currentStatusText.get()}" +
                (if (!auto.isNullOrEmpty()) "\n$auto" else "") +
                (if (!audio.isNullOrEmpty()) "\n$audio" else "")
            uiHandler.postDelayed(this, 1000)
        }
    }

    // ---- Vista previa en tiempo real (la decodificación se hace fuera del hilo de la interfaz)
    private var previewThread: HandlerThread? = null
    private var previewHandler: Handler? = null
    private var lastShownFrame: ByteArray? = null
    private var previewHintVisible = true

    private val previewRunnable = object : Runnable {
        override fun run() {
            val handler = previewHandler ?: return
            val jpeg = CameraRecorderService.latestFrame.get()
            val ageMs = System.currentTimeMillis() - CameraRecorderService.latestFrameTimeMs.get()

            if (jpeg != null && ageMs < 3000L) {
                if (jpeg !== lastShownFrame) {
                    lastShownFrame = jpeg
                    val bmp = decodePreview(jpeg)
                    if (bmp != null) {
                        uiHandler.post {
                            ivPreview.setImageBitmap(bmp)
                            tvPreviewHint.visibility = View.GONE
                        }
                        previewHintVisible = false
                    }
                }
            } else if (!previewHintVisible) {
                previewHintVisible = true
                lastShownFrame = null
                uiHandler.post {
                    ivPreview.setImageDrawable(null)
                    tvPreviewHint.visibility = View.VISIBLE
                }
            }
            handler.postDelayed(this, 80L)
        }
    }

    private fun decodePreview(jpeg: ByteArray): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 960 || bounds.outHeight / sample > 960) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        } catch (_: Exception) {
            null
        }
    }

    private fun startPreview() {
        CameraRecorderService.previewActive.set(true)
        if (previewThread != null) return
        val t = HandlerThread("PreviewDecodeThread").apply { start() }
        previewThread = t
        previewHandler = Handler(t.looper)
        previewHintVisible = true
        lastShownFrame = null
        previewHandler?.post(previewRunnable)
    }

    private fun stopPreview() {
        CameraRecorderService.previewActive.set(false)
        previewHandler?.removeCallbacks(previewRunnable)
        previewThread?.quitSafely()
        previewThread = null
        previewHandler = null
        lastShownFrame = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        ivPreview = findViewById(R.id.ivPreview)
        tvPreviewHint = findViewById(R.id.tvPreviewHint)
        tvRotationLabel = findViewById(R.id.tvRotationLabel)
        cbAutoBrightness = findViewById(R.id.cbAutoBrightness)
        cbTimestamp = findViewById(R.id.cbTimestamp)
        cbStatusLine = findViewById(R.id.cbStatusLine)
        spAudioInput = findViewById(R.id.spAudioInput)
        spTsAlign = findViewById(R.id.spTsAlign)
        spTsSize = findViewById(R.id.spTsSize)
        val btnRotate: Button = findViewById(R.id.btnRotate)

        tvIpUrl = findViewById(R.id.tvIpUrl)
        tvStatus = findViewById(R.id.tvStatus)
        spResolution = findViewById(R.id.spResolution)
        spFps = findViewById(R.id.spFps)
        spIso = findViewById(R.id.spIso)

        cbManualIso = findViewById(R.id.cbManualIso)
        tvManualIsoLabel = findViewById(R.id.tvManualIsoLabel)
        sbManualIso = findViewById(R.id.sbManualIso)

        cbManualExposure = findViewById(R.id.cbManualExposure)
        tvManualExposureLabel = findViewById(R.id.tvManualExposureLabel)
        sbManualExposure = findViewById(R.id.sbManualExposure)

        cbManualFrameDuration = findViewById(R.id.cbManualFrameDuration)
        tvManualFrameDurationLabel = findViewById(R.id.tvManualFrameDurationLabel)
        sbManualFrameDuration = findViewById(R.id.sbManualFrameDuration)

        tvExposureLabel = findViewById(R.id.tvExposureLabel)
        sbExposure = findViewById(R.id.sbExposure)
        tvQualityLabel = findViewById(R.id.tvQualityLabel)
        sbQuality = findViewById(R.id.sbQuality)

        val btnStart: Button = findViewById(R.id.btnStart)
        val btnStop: Button = findViewById(R.id.btnStop)
        val btnApply: Button = findViewById(R.id.btnApply)
        val btnBattery: Button = findViewById(R.id.btnBattery)

        setupControls()

        btnStart.setOnClickListener {
            if (hasAllPermissions()) {
                CameraRecorderService.startService(this)
                uiHandler.postDelayed({ refreshHardwareLists() }, 1200)
            } else {
                requestAllPermissions()
            }
        }

        btnStop.setOnClickListener {
            CameraRecorderService.stopService(this)
        }

        btnApply.setOnClickListener {
            saveCurrentControls()
            CameraRecorderService.restartCameraPipeline(this)
            Toast.makeText(this, "Parámetros guardados y aplicados", Toast.LENGTH_SHORT).show()
        }

        btnBattery.setOnClickListener {
            requestBatteryOptimizationExemption()
        }

        // Cada toque gira el video 90° más (0 -> 90 -> 180 -> 270 -> 0). Se guarda y aplica al instante.
        btnRotate.setOnClickListener {
            val next = (PrefsManager.getRotation(this) + 90) % 360
            PrefsManager.setRotation(this, next)
            updateRotationLabel()
            CameraRecorderService.restartCameraPipeline(this)
            Toast.makeText(this, "Giro del video: $next°", Toast.LENGTH_SHORT).show()
        }

        requestBatteryOptimizationExemption()
        if (hasAllPermissions()) {
            if (PrefsManager.isServiceEnabled(this)) {
                CameraRecorderService.startService(this)
                uiHandler.postDelayed({ refreshHardwareLists() }, 1200)
            }
        } else {
            requestAllPermissions()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshHardwareLists()
        uiHandler.post(statusRefresher)
        startPreview()
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(statusRefresher)
        stopPreview()
    }

    private fun setupControls() {
        val resLabels = resolutionOptions.map { "${it.first}x${it.second}" }
        spResolution.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, resLabels)
        val savedW = PrefsManager.getWidth(this)
        val savedH = PrefsManager.getHeight(this)
        spResolution.setSelection(nearestResolutionIndex(resolutionOptions, savedW, savedH))

        val fpsLabels = fpsOptions.map { "$it FPS" }
        spFps.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, fpsLabels)
        val savedFps = PrefsManager.getFps(this)
        // Debe mostrar exactamente el valor guardado (antes 15 FPS se mostraba como 24 FPS)
        val fpsIdx = fpsOptions.indexOf(savedFps).let { if (it >= 0) it else fpsOptions.indexOf(PrefsManager.DEFAULT_FPS) }
        spFps.setSelection(fpsIdx.coerceAtLeast(0))

        spIso.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, isoOptions)
        val savedIso = PrefsManager.getIso(this)
        val isoIdx = isoOptions.indexOf(savedIso).coerceAtLeast(0)
        spIso.setSelection(isoIdx)

        cbAutoBrightness.isChecked = PrefsManager.isAutoBrightness(this)
        updateRotationLabel()

        // Micrófono de grabación
        spAudioInput.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf(
                "Automático (usa el auricular si está conectado)",
                "Solo micrófono del teléfono",
                "Solo auricular / micrófono externo"
            )
        )
        spAudioInput.setSelection(PrefsManager.getAudioInput(this))

        // Fecha y hora en el video
        cbTimestamp.isChecked = PrefsManager.isTimestampEnabled(this)
        cbStatusLine.isChecked = PrefsManager.isStatusLineEnabled(this)
        spTsAlign.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, listOf("Izquierda", "Derecha")
        )
        spTsAlign.setSelection(PrefsManager.getTimestampAlign(this))
        spTsSize.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("1 - Muy pequeña", "2 - Pequeña", "3 - Mediana", "4 - Grande", "5 - Muy grande", "6 - Enorme")
        )
        spTsSize.setSelection(PrefsManager.getTimestampSize(this) - 1)

        // 1. ISO Manual
        cbManualIso.isChecked = PrefsManager.isManualIsoEnabled(this)
        val savedIsoVal = PrefsManager.getManualIsoValue(this).coerceIn(minIso, maxIso)
        sbManualIso.max = (maxIso - minIso).coerceAtLeast(1)
        sbManualIso.progress = savedIsoVal - minIso
        tvManualIsoLabel.text = "ISO Manual: $savedIsoVal (Rango $minIso-$maxIso)"

        sbManualIso.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val isoVal = minIso + progress
                tvManualIsoLabel.text = "ISO Manual: $isoVal (Rango $minIso-$maxIso)"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // 2. Exposición Manual (ms)
        cbManualExposure.isChecked = PrefsManager.isManualExposureEnabled(this)
        val savedExpMs = PrefsManager.getManualExposureMs(this).coerceIn(minExpMs, maxExpMs)
        sbManualExposure.max = 2000
        sbManualExposure.progress = msToProgress(savedExpMs, minExpMs, maxExpMs, 2000)
        tvManualExposureLabel.text = "Exposición: ${String.format("%.2f", savedExpMs)} ms"

        sbManualExposure.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val expMs = progressToMs(progress, minExpMs, maxExpMs, 2000)
                tvManualExposureLabel.text = "Exposición: ${String.format("%.2f", expMs)} ms"
                enforceFrameDurationConstraintUi()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // 3. Frame Duration Manual (ms)
        cbManualFrameDuration.isChecked = PrefsManager.isManualFrameDurationEnabled(this)
        val savedFdMs = PrefsManager.getManualFrameDurationMs(this).coerceIn(minFdMs, maxFdMs)
        sbManualFrameDuration.max = 5000
        sbManualFrameDuration.progress = msToProgress(savedFdMs, minFdMs, maxFdMs, 5000)
        updateFrameDurationLabel(savedFdMs)

        sbManualFrameDuration.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val fdMs = progressToMs(progress, minFdMs, maxFdMs, 5000)
                updateFrameDurationLabel(fdMs)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val savedExp = PrefsManager.getExposureStep(this)
        sbExposure.max = maxExp - minExp
        sbExposure.progress = (savedExp - minExp).coerceIn(0, sbExposure.max)
        tvExposureLabel.text = "Apertura / Compensación EV: $savedExp"

        sbExposure.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val ev = minExp + progress
                tvExposureLabel.text = "Apertura / Compensación EV: $ev"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val savedQual = PrefsManager.getQualityPercent(this)
        sbQuality.progress = savedQual
        updateQualityLabel(savedQual)

        sbQuality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val p = progress.coerceAtLeast(1)
                updateQualityLabel(p)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun enforceFrameDurationConstraintUi() {
        if (!cbManualExposure.isChecked || !cbManualFrameDuration.isChecked) return
        val expMs = progressToMs(sbManualExposure.progress, minExpMs, maxExpMs, 2000)
        val fdMs = progressToMs(sbManualFrameDuration.progress, minFdMs, maxFdMs, 5000)
        if (fdMs < expMs + 0.5f) {
            val adjustedFd = (expMs + 0.5f).coerceIn(minFdMs, maxFdMs)
            sbManualFrameDuration.progress = msToProgress(adjustedFd, minFdMs, maxFdMs, 5000)
            updateFrameDurationLabel(adjustedFd)
        }
    }

    private fun updateFrameDurationLabel(fdMs: Float) {
        val safeFd = fdMs.coerceAtLeast(0.5f)
        val maxFps = (1000.0 / safeFd).coerceAtLeast(0.1)
        tvManualFrameDurationLabel.text =
            "Frame Duration: ${String.format("%.1f", safeFd)} ms (~${String.format("%.1f", maxFps)} FPS máx)"
    }

    private fun progressToMs(progress: Int, minMs: Float, maxMs: Float, maxSteps: Int): Float {
        if (maxSteps <= 0 || maxMs <= minMs) return minMs
        val ratio = (progress.toFloat() / maxSteps.toFloat()).coerceIn(0f, 1f)
        return minMs + (maxMs - minMs) * ratio
    }

    private fun msToProgress(ms: Float, minMs: Float, maxMs: Float, maxSteps: Int): Int {
        if (maxSteps <= 0 || maxMs <= minMs) return 0
        val ratio = ((ms - minMs) / (maxMs - minMs)).coerceIn(0f, 1f)
        return (ratio * maxSteps).toInt().coerceIn(0, maxSteps)
    }

    /** Índice de la resolución guardada; si no está en la lista, la más parecida (igual que el servicio). */
    private fun nearestResolutionIndex(list: List<Pair<Int, Int>>, w: Int, h: Int): Int {
        if (list.isEmpty()) return 0
        val exact = list.indexOfFirst { it.first == w && it.second == h }
        if (exact >= 0) return exact
        var best = 0
        var bestDiff = Int.MAX_VALUE
        for ((i, r) in list.withIndex()) {
            val diff = kotlin.math.abs(r.first - w) + kotlin.math.abs(r.second - h)
            if (diff < bestDiff) {
                bestDiff = diff
                best = i
            }
        }
        return best
    }

    private fun updateRotationLabel() {
        tvRotationLabel.text = "Giro del video: ${PrefsManager.getRotation(this)}° (horario)"
    }

    /**
     * Actualiza las listas y rangos con los datos reales de la cámara. Solo se reconstruye lo que
     * realmente cambió (así no se pierde lo que el usuario está editando al volver a la pantalla);
     * cuando llegan por primera vez los rangos reales se repone el valor guardado.
     */
    private fun refreshHardwareLists() {
        val hwSizes = CameraRecorderService.supportedSizesCache.get()
        if (!hwSizes.isNullOrEmpty()) {
            val filtered = hwSizes.filter { it.first >= 320 }.distinct()
            if (filtered.isNotEmpty() && filtered != resolutionOptions) {
                val pending = resolutionOptions.getOrNull(spResolution.selectedItemPosition)
                    ?: Pair(PrefsManager.getWidth(this), PrefsManager.getHeight(this))
                resolutionOptions = filtered
                val labels = resolutionOptions.map { "${it.first}x${it.second}" }
                spResolution.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
                spResolution.setSelection(nearestResolutionIndex(resolutionOptions, pending.first, pending.second))
            }
        }

        val hwIso = CameraRecorderService.supportedIsoCache.get()
        if (!hwIso.isNullOrEmpty() && hwIso != isoOptions) {
            val pending = isoOptions.getOrNull(spIso.selectedItemPosition) ?: PrefsManager.getIso(this)
            isoOptions = hwIso
            spIso.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, isoOptions)
            spIso.setSelection(isoOptions.indexOf(pending).coerceAtLeast(0))
        }

        val isoRange = CameraRecorderService.isoRangeCache.get()
        if (isoRange != null && isoRange.second > isoRange.first &&
            (isoRange.first != minIso || isoRange.second != maxIso)
        ) {
            val current = PrefsManager.getManualIsoValue(this)
            minIso = isoRange.first
            maxIso = isoRange.second
            val isoVal = current.coerceIn(minIso, maxIso)
            sbManualIso.max = (maxIso - minIso).coerceAtLeast(1)
            sbManualIso.progress = isoVal - minIso
            tvManualIsoLabel.text = "ISO Manual: $isoVal (Rango $minIso-$maxIso)"
        }

        val expMsRange = CameraRecorderService.exposureMsRangeCache.get()
        if (expMsRange != null && expMsRange.second > expMsRange.first &&
            (expMsRange.first != minExpMs || expMsRange.second != maxExpMs)
        ) {
            val current = PrefsManager.getManualExposureMs(this)
            minExpMs = expMsRange.first
            maxExpMs = expMsRange.second
            val expMs = current.coerceIn(minExpMs, maxExpMs)
            sbManualExposure.progress = msToProgress(expMs, minExpMs, maxExpMs, 2000)
            tvManualExposureLabel.text = "Exposición: ${String.format("%.2f", expMs)} ms"
        }

        val fdMsRange = CameraRecorderService.frameDurationMsRangeCache.get()
        if (fdMsRange != null && fdMsRange.second > fdMsRange.first &&
            (fdMsRange.first != minFdMs || fdMsRange.second != maxFdMs)
        ) {
            val current = PrefsManager.getManualFrameDurationMs(this)
            minFdMs = fdMsRange.first
            maxFdMs = fdMsRange.second
            val fdMs = current.coerceIn(minFdMs, maxFdMs)
            sbManualFrameDuration.progress = msToProgress(fdMs, minFdMs, maxFdMs, 5000)
            updateFrameDurationLabel(fdMs)
        }

        val expRange = CameraRecorderService.exposureRangeCache.get()
        if (expRange != null && expRange.second > expRange.first &&
            (expRange.first != minExp || expRange.second != maxExp)
        ) {
            val current = PrefsManager.getExposureStep(this)
            minExp = expRange.first
            maxExp = expRange.second
            val ev = current.coerceIn(minExp, maxExp)
            sbExposure.max = maxExp - minExp
            sbExposure.progress = ev - minExp
            tvExposureLabel.text = "Apertura / Compensación EV: $ev"
        }
    }

    private fun updateQualityLabel(percent: Int) {
        val bps = PrefsManager.computeSafeVideoBitrate(percent)
        val mbps = String.format("%.2f", bps / 1_000_000.0)
        val approxMb15s = String.format("%.1f", PrefsManager.estimateMbPerSegment(bps))
        tvQualityLabel.text = "Calidad: $percent% ($mbps Mbps -> ~$approxMb15s MB por video de 15 s)"
    }

    private fun saveCurrentControls() {
        val chosenRes = resolutionOptions.getOrElse(spResolution.selectedItemPosition) { Pair(PrefsManager.DEFAULT_WIDTH, PrefsManager.DEFAULT_HEIGHT) }
        val chosenFps = fpsOptions.getOrElse(spFps.selectedItemPosition) { PrefsManager.DEFAULT_FPS }
        val chosenIso = isoOptions.getOrElse(spIso.selectedItemPosition) { "auto" }

        val manualIsoOn = cbManualIso.isChecked
        val manualIsoVal = (minIso + sbManualIso.progress).coerceIn(minIso, maxIso)

        val manualExpOn = cbManualExposure.isChecked
        var manualExpMs = progressToMs(sbManualExposure.progress, minExpMs, maxExpMs, 2000)

        val manualFdOn = cbManualFrameDuration.isChecked
        var manualFdMs = progressToMs(sbManualFrameDuration.progress, minFdMs, maxFdMs, 5000)

        if (manualExpOn && manualFdOn && manualFdMs < manualExpMs + 0.5f) {
            manualFdMs = (manualExpMs + 0.5f).coerceIn(minFdMs, maxFdMs)
            if (manualExpMs > manualFdMs) {
                manualExpMs = manualFdMs
            }
        }

        val chosenEv = minExp + sbExposure.progress
        val chosenQuality = sbQuality.progress.coerceAtLeast(1)

        PrefsManager.saveAudioInput(this, spAudioInput.selectedItemPosition)

        PrefsManager.saveTimestamp(
            this,
            cbTimestamp.isChecked,
            spTsAlign.selectedItemPosition,
            spTsSize.selectedItemPosition + 1,
            cbStatusLine.isChecked
        )

        PrefsManager.saveSettings(
            this,
            chosenRes.first,
            chosenRes.second,
            chosenFps,
            chosenIso,
            chosenEv,
            chosenQuality,
            manualIsoOn,
            manualIsoVal,
            manualExpOn,
            manualExpMs,
            manualFdOn,
            manualFdMs,
            cbAutoBrightness.isChecked
        )
    }

    private fun hasAllPermissions(): Boolean {
        val perms = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
        return perms.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestAllPermissions() {
        val perms = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
        ActivityCompat.requestPermissions(this, perms, permRequestCode)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == permRequestCode) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                CameraRecorderService.startService(this)
                uiHandler.postDelayed({ refreshHardwareLists() }, 1200)
            } else {
                Toast.makeText(this, "Se requieren permisos de cámara, audio y almacenamiento", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                }
            }
        }
    }
}
