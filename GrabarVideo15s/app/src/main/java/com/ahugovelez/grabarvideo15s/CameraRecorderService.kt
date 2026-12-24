package com.ahugovelez.grabarvideo15s

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Range
import androidx.core.app.NotificationCompat
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@Suppress("DEPRECATION")
class CameraRecorderService : Service(), Camera.PreviewCallback {

    companion object {
        const val OUTPUT_DIR_PATH = "/storage/emulated/0/GrabarVideo15s"
        const val HTTP_PORT = 8080
        private const val CHANNEL_ID = "grabar_video_15s_channel"
        private const val NOTIFICATION_ID = 202
        private const val MS_TO_NS = 1_000_000L

        // ISO que se fija "sí o sí" de noche. Se limita al máximo real del sensor (en tu Moto E6 Play: 6400).
        private const val NIGHT_ISO_TARGET = 6400

        val isRunning = AtomicReference(false)
        val currentStatusText = AtomicReference("Detenido")
        val currentIpUrl = AtomicReference("http://0.0.0.0:$HTTP_PORT/shot.jpg")
        val supportedSizesCache = AtomicReference<List<Pair<Int, Int>>>(emptyList())
        val supportedIsoCache = AtomicReference<List<String>>(listOf("auto", "100", "200", "400", "800", "1600"))
        val exposureRangeCache = AtomicReference(Pair(-12, 12))

        val manualSensorSupportedCache = AtomicReference(false)
        val isoRangeCache = AtomicReference(Pair(100, 1600))
        val exposureMsRangeCache = AtomicReference(Pair(0.1f, 200.0f))
        val frameDurationMsRangeCache = AtomicReference(Pair(16.6f, 500.0f))
        val activeApiLabel = AtomicReference("Camera2")

        // Último cuadro JPEG (ya girado) para la vista previa de la app y el servidor HTTP
        val latestFrame = AtomicReference<ByteArray?>(null)
        val latestFrameTimeMs = AtomicLong(0L)

        // true mientras la pantalla de la app está visible (vista previa más fluida)
        val previewActive = AtomicBoolean(false)

        // Texto informativo del control de brillo automático
        val autoBrightnessInfo = AtomicReference("")

        // Micrófono que se está usando realmente (teléfono, auricular, USB...)
        val audioInputInfo = AtomicReference("")

        // Texto de la 2ª línea del video, p. ej. "W70% B100%+" (WiFi y batería)
        val statusLine = AtomicReference("")

        fun startService(context: Context) {
            PrefsManager.setServiceEnabled(context, true)
            val intent = Intent(context, CameraRecorderService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            PrefsManager.setServiceEnabled(context, false)
            context.stopService(Intent(context, CameraRecorderService::class.java))
        }

        fun restartCameraPipeline(context: Context) {
            if (isRunning.get() == true) {
                val intent = Intent(context, CameraRecorderService::class.java).apply {
                    action = "ACTION_RECONFIGURE"
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }
    }

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    private var minIsoHw = 100
    private var maxIsoHw = 1600
    private var minExposureNs = 100_000L
    private var maxExposureNs = 200_000_000L
    private var maxFrameDurationNs = 500_000_000L

    private var camera1: Camera? = null
    private var dummySurfaceTexture: SurfaceTexture? = null

    private var segmenter: SeamlessMp4Segmenter? = null
    private var httpServer: MjpegHttpServer? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoController: AutoBrightnessController? = null
    private var autoEnabled = false
    private var repeatingBuilder: CaptureRequest.Builder? = null
    private var aeCompMin = 0
    private var aeCompMax = 0
    private var userEv = 0
    private var nightCapable = false
    private val nightDetector = NightModeDetector()
    private val statusLineTick = object : Runnable {
        override fun run() {
            try {
                statusLine.set(buildStatusLine())
            } catch (_: Exception) {
            }
            mainHandler.postDelayed(this, 3000L)
        }
    }

    private val autoTick = object : Runnable {
        override fun run() {
            try {
                doAutoBrightnessTick()
            } catch (_: Exception) {
            }
            if (autoEnabled) mainHandler.postDelayed(this, 1000L)
        }
    }
    private var actualWidth = PrefsManager.DEFAULT_WIDTH
    private var actualHeight = PrefsManager.DEFAULT_HEIGHT
    private var rotationDeg = 0
    private var segmentsRecorded = 0

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Iniciando cámara..."))
        acquireWakeLock()
        startHttpServer()
        startCameraAndRecording()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification(currentStatusText.get() ?: "Activo"))
        if (intent?.action == "ACTION_RECONFIGURE") {
            stopCameraAndRecording()
            startCameraAndRecording()
        } else if (!isCameraActive()) {
            startCameraAndRecording()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning.set(false)
        currentStatusText.set("Detenido")
        stopCameraAndRecording()
        httpServer?.stop()
        httpServer = null
        releaseWakeLock()
        super.onDestroy()
    }

    private fun isCameraActive(): Boolean = cameraDevice != null || camera1 != null

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GrabarVideo15s::CameraLock").apply {
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun startHttpServer() {
        val ip = NetworkUtils.getLocalIpAddress()
        currentIpUrl.set("http://$ip:$HTTP_PORT/shot.jpg")
        httpServer = MjpegHttpServer(HTTP_PORT) {
            latestFrame.get()
        }.apply { start() }
    }

    private fun startCameraAndRecording() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && tryStartCamera2()) {
            return
        }
        startCamera1Fallback()
    }

    @SuppressLint("MissingPermission")
    private fun tryStartCamera2(): Boolean {
        try {
            val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = manager.cameraIdList.firstOrNull { id ->
                val chars = manager.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: return false

            val chars = manager.getCameraCharacteristics(cameraId)
            val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY

            if (hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY) {
                return false
            }

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val hasManualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
            manualSensorSupportedCache.set(hasManualSensor)

            val map: StreamConfigurationMap? = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
                ?.map { Pair(it.width, it.height) }
                ?: emptyList()
            if (sizes.isNotEmpty()) {
                supportedSizesCache.set(sizes)
            }

            val reqW = PrefsManager.getWidth(this)
            val reqH = PrefsManager.getHeight(this)
            val chosen = chooseBestSize(sizes, reqW, reqH)
            actualWidth = chosen.first
            actualHeight = chosen.second

            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            if (isoRange != null) {
                minIsoHw = isoRange.lower
                maxIsoHw = isoRange.upper
                isoRangeCache.set(Pair(minIsoHw, maxIsoHw))
            }

            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            if (expRange != null) {
                minExposureNs = expRange.lower
                maxExposureNs = expRange.upper
                exposureMsRangeCache.set(
                    Pair(
                        (minExposureNs / 1_000_000.0).toFloat(),
                        (maxExposureNs / 1_000_000.0).toFloat()
                    )
                )
            }

            val maxFd = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)
            if (maxFd != null && maxFd > 0L) {
                maxFrameDurationNs = maxFd
                val minFdMs = (1000.0 / PrefsManager.getFps(this).coerceAtLeast(1)).toFloat()
                val maxFdMs = (maxFrameDurationNs / 1_000_000.0).toFloat()
                frameDurationMsRangeCache.set(Pair(minFdMs, maxFdMs))
            }

            val aeCompRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            if (aeCompRange != null) {
                exposureRangeCache.set(Pair(aeCompRange.lower, aeCompRange.upper))
            }

            startSegmenter()

            val thread = HandlerThread("Camera2BgThread").apply { start() }
            cameraThread = thread
            val handler = Handler(thread.looper)
            cameraHandler = handler

            val reader = ImageReader.newInstance(actualWidth, actualHeight, ImageFormat.YUV_420_888, 2)
            reader.setOnImageAvailableListener({ ir ->
                val image = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    segmenter?.submitYuv420Image(image)
                    publishLatestJpeg()
                } catch (_: Exception) {
                } finally {
                    image.close()
                }
            }, handler)
            imageReader = reader

            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    activeApiLabel.set(if (hasManualSensor) "Camera2 (Manual)" else "Camera2 (Auto/EV)")
                    createCaptureSession(device, reader, chars)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    cameraDevice = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    cameraDevice = null
                    currentStatusText.set("Error Camera2 código $error")
                }
            }, handler)

            return true
        } catch (_: Exception) {
            stopCamera2Only()
            return false
        }
    }

    private fun createCaptureSession(
        device: CameraDevice,
        reader: ImageReader,
        chars: CameraCharacteristics
    ) {
        try {
            var adaptiveWanted = false
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val supportsManual = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

            val manualIsoOn = PrefsManager.isManualIsoEnabled(this)
            val manualExpOn = PrefsManager.isManualExposureEnabled(this)
            val manualFdOn = PrefsManager.isManualFrameDurationEnabled(this)

            var requestedExposureNs = (PrefsManager.getManualExposureMs(this) * MS_TO_NS)
                .toLong()
                .coerceIn(minExposureNs, maxExposureNs)

            var requestedFrameDurationNs = (PrefsManager.getManualFrameDurationMs(this) * MS_TO_NS)
                .toLong()
                .coerceIn(1_000_000L, maxFrameDurationNs)

            if (manualExpOn && manualFdOn) {
                if (requestedFrameDurationNs < requestedExposureNs + 500_000L) {
                    requestedFrameDurationNs = (requestedExposureNs + 500_000L).coerceAtMost(maxFrameDurationNs)
                    if (requestedExposureNs > requestedFrameDurationNs) {
                        requestedExposureNs = requestedFrameDurationNs
                    }
                }
            }

            if (supportsManual && (manualIsoOn || manualExpOn)) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)

                val targetIso = if (manualIsoOn) {
                    PrefsManager.getManualIsoValue(this).coerceIn(minIsoHw, maxIsoHw)
                } else {
                    minIsoHw.coerceIn(minIsoHw, maxIsoHw)
                }
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)

                val targetExpNs = if (manualExpOn) {
                    requestedExposureNs
                } else {
                    33_333_333L.coerceIn(minExposureNs, maxExposureNs)
                }
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExpNs)
            } else {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                val evStep = PrefsManager.getExposureStep(this)
                val compRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                if (compRange != null) {
                    builder.set(
                        CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                        evStep.coerceIn(compRange.lower, compRange.upper)
                    )
                }

                // Brillo automático día/noche: se permite que la cámara baje los FPS de noche
                // (exposiciones más largas = imagen más clara) y se corrige el EV según el brillo medido.
                if (PrefsManager.isAutoBrightness(this)) {
                    val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    if (ranges != null && ranges.isNotEmpty()) {
                        val idx = pickFpsRangeIndex(
                            IntArray(ranges.size) { ranges[it].lower },
                            IntArray(ranges.size) { ranges[it].upper },
                            PrefsManager.getFps(this),
                            5
                        )
                        if (idx >= 0) {
                            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(ranges[idx].lower, ranges[idx].upper))
                        }
                    }
                    if (compRange != null && compRange.upper > compRange.lower) {
                        aeCompMin = compRange.lower
                        aeCompMax = compRange.upper
                        userEv = evStep.coerceIn(compRange.lower, compRange.upper)
                        adaptiveWanted = true
                        // Solo se puede fijar el ISO a mano si el sensor soporta control manual
                        nightCapable = supportsManual
                    }
                }
            }

            if (supportsManual && manualFdOn) {
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, requestedFrameDurationNs)
            }

            device.createCaptureSession(
                listOf(reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        try {
                            session.setRepeatingRequest(builder.build(), null, cameraHandler)
                            repeatingBuilder = builder
                            if (adaptiveWanted) startAutoBrightness()
                            isRunning.set(true)
                            val ip = NetworkUtils.getLocalIpAddress()
                            currentIpUrl.set("http://$ip:$HTTP_PORT/shot.jpg")
                            val status = "Grabando ${outputWidth()}x${outputHeight()} (${activeApiLabel.get()}) | http://$ip:$HTTP_PORT/shot.jpg"
                            currentStatusText.set(status)
                            updateNotification(status)
                        } catch (e: Exception) {
                            currentStatusText.set("Error al iniciar captura: ${e.message}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        currentStatusText.set("Falló configuración de sesión Camera2")
                    }
                },
                cameraHandler
            )
        } catch (e: Exception) {
            currentStatusText.set("Error sesión Camera2: ${e.message}")
        }
    }

    private fun startCamera1Fallback() {
        try {
            manualSensorSupportedCache.set(false)
            activeApiLabel.set("Camera1 Fallback")

            val cam = Camera.open(Camera.CameraInfo.CAMERA_FACING_BACK)
            val params = cam.parameters

            val sizes = params.supportedPreviewSizes?.map { Pair(it.width, it.height) } ?: emptyList()
            if (sizes.isNotEmpty()) {
                supportedSizesCache.set(sizes)
            }

            val reqW = PrefsManager.getWidth(this)
            val reqH = PrefsManager.getHeight(this)
            val chosen = chooseBestSize(sizes, reqW, reqH)
            actualWidth = chosen.first
            actualHeight = chosen.second
            params.setPreviewSize(actualWidth, actualHeight)
            params.previewFormat = ImageFormat.NV21

            val reqFps = if (PrefsManager.isManualFrameDurationEnabled(this)) {
                val fdMs = PrefsManager.getManualFrameDurationMs(this).coerceAtLeast(10f)
                ((1000f / fdMs).toInt().coerceIn(5, 30)) * 1000
            } else {
                PrefsManager.getFps(this) * 1000
            }

            val adaptiveCam1 = PrefsManager.isAutoBrightness(this) &&
                !PrefsManager.isManualIsoEnabled(this) &&
                PrefsManager.getIso(this) == "auto"

            val fpsRanges = params.supportedPreviewFpsRange
            if (!fpsRanges.isNullOrEmpty()) {
                var rangeIdx = -1
                if (adaptiveCam1) {
                    // Permite bajar los FPS de noche para ganar luz
                    rangeIdx = pickFpsRangeIndex(
                        IntArray(fpsRanges.size) { fpsRanges[it][Camera.Parameters.PREVIEW_FPS_MIN_INDEX] },
                        IntArray(fpsRanges.size) { fpsRanges[it][Camera.Parameters.PREVIEW_FPS_MAX_INDEX] },
                        reqFps,
                        5000
                    )
                }
                if (rangeIdx < 0) {
                    var minDiff = Int.MAX_VALUE
                    for ((i, r) in fpsRanges.withIndex()) {
                        val diff = kotlin.math.abs(r[Camera.Parameters.PREVIEW_FPS_MAX_INDEX] - reqFps)
                        if (diff < minDiff) {
                            minDiff = diff
                            rangeIdx = i
                        }
                    }
                }
                val bestRange = fpsRanges[rangeIdx.coerceAtLeast(0)]
                params.setPreviewFpsRange(
                    bestRange[Camera.Parameters.PREVIEW_FPS_MIN_INDEX],
                    bestRange[Camera.Parameters.PREVIEW_FPS_MAX_INDEX]
                )
            }

            val isoValuesRaw = params.get("iso-values") ?: params.get("iso-mode-values")
            if (!isoValuesRaw.isNullOrBlank()) {
                val parsed = isoValuesRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                if (parsed.isNotEmpty()) {
                    supportedIsoCache.set(parsed)
                }
            }
            val desiredIso = if (PrefsManager.isManualIsoEnabled(this)) {
                PrefsManager.getManualIsoValue(this).toString()
            } else {
                PrefsManager.getIso(this)
            }
            if (params.get("iso") != null) {
                params.set("iso", desiredIso)
            } else if (params.get("iso-speed") != null) {
                params.set("iso-speed", desiredIso)
            }

            val minExp = params.minExposureCompensation
            val maxExp = params.maxExposureCompensation
            exposureRangeCache.set(Pair(minExp, maxExp))
            val desiredExp = PrefsManager.getExposureStep(this).coerceIn(minExp, maxExp)
            params.exposureCompensation = desiredExp
            val cam1AutoOk = adaptiveCam1 && maxExp > minExp
            if (cam1AutoOk) {
                aeCompMin = minExp
                aeCompMax = maxExp
                userEv = desiredExp
            }

            val focusModes = params.supportedFocusModes
            if (focusModes != null && focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO
            }

            cam.parameters = params
            startSegmenter()

            val bufSize = actualWidth * actualHeight * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8
            cam.addCallbackBuffer(ByteArray(bufSize))
            cam.addCallbackBuffer(ByteArray(bufSize))
            cam.setPreviewCallbackWithBuffer(this)

            val st = SurfaceTexture(10)
            dummySurfaceTexture = st
            cam.setPreviewTexture(st)
            cam.startPreview()

            camera1 = cam
            if (cam1AutoOk) startAutoBrightness()
            isRunning.set(true)
            val ip = NetworkUtils.getLocalIpAddress()
            currentIpUrl.set("http://$ip:$HTTP_PORT/shot.jpg")
            val initStatus = "Grabando ${outputWidth()}x${outputHeight()} (${activeApiLabel.get()}) | http://$ip:$HTTP_PORT/shot.jpg"
            currentStatusText.set(initStatus)
            updateNotification(initStatus)
        } catch (e: Exception) {
            val err = "Error cámara: ${e.message}"
            currentStatusText.set(err)
            updateNotification(err)
        }
    }

    private fun startSegmenter() {
        segmenter?.stop()
        val qualityPct = PrefsManager.getQualityPercent(this)
        val bitrate = PrefsManager.computeSafeVideoBitrate(qualityPct)
        val outDir = File(OUTPUT_DIR_PATH)
        rotationDeg = PrefsManager.getRotation(this)

        segmenter = SeamlessMp4Segmenter(
            context = applicationContext,
            outputDir = outDir,
            width = actualWidth,
            height = actualHeight,
            fps = PrefsManager.getFps(this),
            videoBitrate = bitrate,
            rotationDegrees = rotationDeg,
            audioInputMode = PrefsManager.getAudioInput(this),
            timestampEnabled = PrefsManager.isTimestampEnabled(this),
            timestampAlignRight = PrefsManager.getTimestampAlign(this) == 1,
            timestampStatusLine = PrefsManager.isStatusLineEnabled(this),
            timestampScale = PrefsManager.getTimestampSize(this),
            onSegmentCompleted = { _ -> },
            onStatsUpdated = { count, info ->
                segmentsRecorded = count
                val ip = NetworkUtils.getLocalIpAddress()
                currentIpUrl.set("http://$ip:$HTTP_PORT/shot.jpg")
                val status = "Grabando ${outputWidth()}x${outputHeight()} @ ${PrefsManager.getFps(this)}fps | Videos: $count | $info"
                currentStatusText.set(status)
                updateNotification(status)
            }
        ).apply { start() }
        startStatusLine()
    }

    private fun publishLatestJpeg() {
        val jpeg = segmenter?.getLatestJpegBytes() ?: return
        if (jpeg !== latestFrame.get()) {
            latestFrame.set(jpeg)
            latestFrameTimeMs.set(System.currentTimeMillis())
        }
    }

    private fun outputWidth(): Int = if (rotationDeg == 90 || rotationDeg == 270) actualHeight else actualWidth
    private fun outputHeight(): Int = if (rotationDeg == 90 || rotationDeg == 270) actualWidth else actualHeight

    override fun onPreviewFrame(data: ByteArray?, camera: Camera?) {
        if (data == null || camera == null) return
        try {
            segmenter?.submitNv21Frame(data, actualWidth, actualHeight)
            publishLatestJpeg()
        } catch (_: Exception) {
        } finally {
            camera.addCallbackBuffer(data)
        }
    }

    private fun stopCamera2Only() {
        repeatingBuilder = null
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null

        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            cameraThread?.quitSafely()
            cameraThread?.join(500)
        } catch (_: Exception) {
        }
        cameraThread = null
        cameraHandler = null
    }

    private fun stopCameraAndRecording() {
        stopStatusLine()
        stopAutoBrightness()
        stopCamera2Only()

        try {
            camera1?.setPreviewCallbackWithBuffer(null)
            camera1?.stopPreview()
            camera1?.release()
        } catch (_: Exception) {
        }
        camera1 = null

        try {
            dummySurfaceTexture?.release()
        } catch (_: Exception) {
        }
        dummySurfaceTexture = null

        segmenter?.stop()
        segmenter = null
        latestFrame.set(null)
    }

    /**
     * Elige el rango de FPS de la cámara que permita bajar más los cuadros por segundo de noche
     * (exposiciones más largas = imagen más clara) sin pasar mucho del FPS pedido.
     * @return índice elegido, o -1 si no hay datos. 'minFloor' evita rangos que bajan a casi 0 FPS.
     */
    private fun pickFpsRangeIndex(lowers: IntArray, uppers: IntArray, wantFps: Int, minFloor: Int): Int {
        if (lowers.isEmpty() || lowers.size != uppers.size) return -1
        // wantFps y minFloor deben venir en la misma unidad que los rangos
        // (Camera2: FPS, p. ej. 24; Camera1: milésimas, p. ej. 24000)
        val want = wantFps

        val capable = uppers.indices.filter { uppers[it] >= want }
        if (capable.isEmpty()) {
            return uppers.indices.maxByOrNull { uppers[it] } ?: -1
        }
        val minUpper = capable.minOf { uppers[it] }
        val limit = maxOf(want * 3 / 2, minUpper)
        var pool = capable.filter { uppers[it] <= limit }
        val floorOk = pool.filter { lowers[it] >= minFloor }
        if (floorOk.isNotEmpty()) pool = floorOk
        return pool.minWithOrNull(compareBy<Int>({ lowers[it] }, { uppers[it] })) ?: -1
    }

    /** Lee batería y WiFi cada 3 s en el hilo principal (nunca en el hilo del video). */
    private fun startStatusLine() {
        mainHandler.removeCallbacks(statusLineTick)
        if (PrefsManager.isTimestampEnabled(this) && PrefsManager.isStatusLineEnabled(this)) {
            mainHandler.post(statusLineTick)
        } else {
            statusLine.set("")
        }
    }

    private fun stopStatusLine() {
        mainHandler.removeCallbacks(statusLineTick)
        statusLine.set("")
    }

    private fun buildStatusLine(): String {
        // WiFi: señal en % aproximado, o null si no hay WiFi conectado
        var wifiPct: Int? = null
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val info = wm.connectionInfo
            if (info != null && info.networkId != -1 && info.rssi > -127) {
                wifiPct = StatusLineFormat.wifiPercent(info.rssi)
            }
        } catch (_: Exception) {
        }

        // Batería: no requiere permisos (aviso del sistema)
        var batPct: Int? = null
        var charging = false
        try {
            val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (i != null) {
                val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) batPct = (level * 100) / scale
                val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
            }
        } catch (_: Exception) {
        }
        return StatusLineFormat.format(wifiPct, batPct, charging)
    }

    private fun startAutoBrightness() {
        mainHandler.removeCallbacks(autoTick)
        autoController = AutoBrightnessController().also { it.reset() }
        nightDetector.reset()
        autoEnabled = true
        autoBrightnessInfo.set("Brillo auto: midiendo...")
        mainHandler.postDelayed(autoTick, 2000L)
    }

    private fun stopAutoBrightness() {
        autoEnabled = false
        mainHandler.removeCallbacks(autoTick)
        nightDetector.reset()
        nightCapable = false
        autoController = null
        autoBrightnessInfo.set("")
    }

    private fun doAutoBrightnessTick() {
        val ctl = autoController ?: return
        val luma = segmenter?.latestMeanLuma ?: -1
        if (luma < 0) return

        // MODO NOCHE: ISO fijo en el máximo. Solo se vigila si ya amaneció.
        if (nightDetector.isNight) {
            if (nightDetector.update(luma, true)) {
                exitNightMode()
            } else {
                autoBrightnessInfo.set("NOCHE: ISO ${nightIso()} fijo (máx.), luma $luma/255")
            }
            return
        }

        // MODO DÍA/AUTO: corrección de EV según el brillo medido
        val changed = ctl.update(luma, aeCompMin - userEv, aeCompMax - userEv)
        val ev = (userEv + ctl.offset).coerceIn(aeCompMin, aeCompMax)
        autoBrightnessInfo.set("Brillo auto: luma $luma/255, EV ${if (ev > 0) "+" else ""}$ev")
        if (changed) applyExposureCompensation(ev)

        // Si el EV ya llegó a su tope y la imagen sigue oscura -> es de noche: ISO al máximo
        if (nightCapable && nightDetector.update(luma, ev >= aeCompMax)) {
            enterNightMode()
        }
    }

    private fun nightIso(): Int = NIGHT_ISO_TARGET.coerceIn(minIsoHw, maxIsoHw)

    /** Pasa a exposición manual con el ISO al máximo (la cámara deja de elegir el ISO por su cuenta). */
    private fun enterNightMode() {
        val builder = repeatingBuilder
        val session = captureSession
        if (builder == null || session == null) {
            nightDetector.reset()
            return
        }
        // Tiempo de exposición = duración de un cuadro a los FPS elegidos (más luz bajando los FPS)
        val fps = PrefsManager.getFps(this).coerceAtLeast(5)
        val exposureNs = (1_000_000_000L / fps).coerceIn(minExposureNs, maxExposureNs)
        val frameNs = (exposureNs + 500_000L).coerceAtMost(maxFrameDurationNs)

        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, nightIso())
        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, minOf(exposureNs, frameNs))
        builder.set(CaptureRequest.SENSOR_FRAME_DURATION, frameNs)
        try {
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
            autoBrightnessInfo.set("NOCHE: ISO ${nightIso()} fijo (máx.)")
        } catch (_: Exception) {
            nightDetector.reset()
        }
    }

    /** Vuelve al modo automático normal (AE encendido) cuando amanece. */
    private fun exitNightMode() {
        autoController?.reset()
        val builder = repeatingBuilder
        val session = captureSession
        if (builder == null || session == null) return
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, userEv)
        try {
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (_: Exception) {
        }
    }

    private fun applyExposureCompensation(ev: Int) {
        val builder = repeatingBuilder
        val session = captureSession
        if (builder != null && session != null) {
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
            return
        }
        val cam = camera1
        if (cam != null) {
            val p = cam.parameters
            p.exposureCompensation = ev
            cam.parameters = p
        }
    }

    private fun chooseBestSize(sizes: List<Pair<Int, Int>>, reqW: Int, reqH: Int): Pair<Int, Int> {
        if (sizes.isEmpty()) return Pair(reqW, reqH)
        sizes.firstOrNull { it.first == reqW && it.second == reqH }?.let { return it }
        return sizes.minByOrNull {
            kotlin.math.abs(it.first - reqW) + kotlin.math.abs(it.second - reqH)
        } ?: Pair(PrefsManager.DEFAULT_WIDTH, PrefsManager.DEFAULT_HEIGHT)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Grabar Video 15s",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Grabar Video 15s")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSound(null)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
