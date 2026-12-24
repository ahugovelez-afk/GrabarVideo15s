package com.ahugovelez.grabarvideo15s

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Graba video H.264 + audio AAC en archivos MP4 consecutivos de 15 segundos.
 *
 * Optimizaciones de tamaño respecto a la versión anterior:
 *  - Bitrate constante (CBR) para que el tamaño sea predecible.
 *  - Los frames se limitan a los FPS configurados (antes se codificaban a los FPS
 *    reales de la cámara, lo que inflaba el tamaño).
 *  - Keyframe natural cada 2 s (antes 1 s) y un keyframe forzado justo a los 15 s,
 *    por lo que cada archivo dura 15 s exactos sin necesidad de keyframes frecuentes.
 *  - Audio AAC mono a 64 kbps.
 *  - Tiempos de cada archivo normalizados a 0 (duración correcta en cualquier reproductor).
 */
class SeamlessMp4Segmenter(
    private val context: Context,
    private val outputDir: File,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val videoBitrate: Int,
    private val rotationDegrees: Int = 0,
    private val audioInputMode: Int = AudioInputChoice.AUTO,
    private val timestampEnabled: Boolean = false,
    private val timestampAlignRight: Boolean = false,
    private val timestampStatusLine: Boolean = false,
    private val timestampScale: Int = PrefsManager.DEFAULT_TIMESTAMP_SIZE,
    private val onSegmentCompleted: (File) -> Unit,
    private val onStatsUpdated: (segmentsCount: Int, currentFileName: String) -> Unit
) {
    companion object {
        private const val SEGMENT_DURATION_US = 15_000_000L // 15 segundos
        // Tope de seguridad por archivo (solo se activa si el codificador se desvía mucho del bitrate)
        private const val MAX_SEGMENT_BYTES = 16L * 1024L * 1024L
        private const val AUDIO_SAMPLE_RATE = 44100
        private const val KEY_FRAME_INTERVAL_SEC = 2
        private const val AUDIO_WAIT_TIMEOUT_NS = 1_500_000_000L
        private const val JPEG_INTERVAL_FAST_MS = 125L  // app abierta: vista previa fluida (~8 fps)
        private const val JPEG_INTERVAL_SLOW_MS = 250L  // app cerrada: solo servidor HTTP
        private const val LUMA_INTERVAL_MS = 250L

        private const val TILE = 32 // lado del bloque para girar 90/270 sin fallos de caché

        private const val MODE_I420 = 0
        private const val MODE_NV12 = 1
        private const val MODE_NV21 = 2
    }

    private val safeFps = fps.coerceIn(5, 60)
    private val frameIntervalUs = 1_000_000L / safeFps

    // Giro horario en múltiplos de 90°. Con 90/270 el video sale con ancho y alto intercambiados.
    private val rotation = (((rotationDegrees / 90) % 4) + 4) % 4 * 90
    private val outWidth = if (rotation == 90 || rotation == 270) height else width
    private val outHeight = if (rotation == 90 || rotation == 270) width else height

    // Fecha y hora dibujada directamente en el plano de brillo (sin Canvas, sin costo apreciable)
    private val timestampOverlay: TimestampOverlay? =
        if (timestampEnabled) {
            TimestampOverlay(outWidth, outHeight, timestampScale, timestampAlignRight, timestampStatusLine)
        } else {
            null
        }

    /** Brillo medio (0..255) del último cuadro analizado, o -1 si aún no hay datos. */
    @Volatile var latestMeanLuma: Int = -1
        private set

    private val isRunning = AtomicBoolean(false)
    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null

    private var muxer: MediaMuxer? = null
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1

    @Volatile private var muxerStarted = false
    @Volatile private var audioExpected = false
    @Volatile private var segmentStartPtsUs = -1L
    @Volatile private var syncRequestedForSegment = false

    private var videoFormatOutput: MediaFormat? = null
    private var audioFormatOutput: MediaFormat? = null
    private var audioWaitStartNs = 0L

    private var currentFile: File? = null
    private var baseNanoTime = 0L
    private var approxBytesWritten = 0L
    private val completedSegments = AtomicInteger(0)
    private val writeInfo = MediaCodec.BufferInfo()

    private val muxerLock = Object()
    private val frameQueueLock = Object()
    private var audioThread: Thread? = null
    private var encoderThread: Thread? = null

    private val encoderInputYuv = ByteArray(width * height * 3 / 2)
    private val pendingYuv420 = ByteArray(width * height * 3 / 2)
    private var hasPendingFrame = false
    private var rowScratch = ByteArray(0)

    private val latestJpegLock = Object()
    private var latestJpeg: ByteArray? = null
    private var lastJpegEncodeMs = 0L
    private var lastLumaMs = 0L
    private val jpegRect = Rect(0, 0, outWidth, outHeight)
    private val jpegStream = ByteArrayOutputStream(65536)

    private val fileNameFormatter = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    private var colorFormat = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar

    fun start() {
        if (isRunning.getAndSet(true)) return
        try {
            if (!outputDir.exists()) outputDir.mkdirs()

            baseNanoTime = System.nanoTime()
            setupVideoEncoder()
            setupAudioEncoder()
            startAudioCaptureThread()
            startVideoEncoderThread()
        } catch (e: Exception) {
            // Si algo falla al arrancar, liberar todo para no dejar recursos colgados
            isRunning.set(false)
            releaseAllLocked()
            throw e
        }
    }

    fun stop() {
        if (!isRunning.getAndSet(false)) return
        CameraRecorderService.audioInputInfo.set("")
        synchronized(frameQueueLock) {
            frameQueueLock.notifyAll()
        }
        try {
            encoderThread?.join(1200)
        } catch (_: Exception) {
        }
        try {
            audioThread?.join(1000)
        } catch (_: Exception) {
        }
        releaseAllLocked()
    }

    private fun releaseAllLocked() {
        synchronized(muxerLock) {
            closeCurrentMuxerLocked()
            try {
                videoEncoder?.stop()
            } catch (_: Exception) {
            }
            try {
                videoEncoder?.release()
            } catch (_: Exception) {
            }
            videoEncoder = null

            try {
                audioEncoder?.stop()
            } catch (_: Exception) {
            }
            try {
                audioEncoder?.release()
            } catch (_: Exception) {
            }
            audioEncoder = null

            try {
                audioRecord?.stop()
            } catch (_: Exception) {
            }
            try {
                audioRecord?.release()
            } catch (_: Exception) {
            }
            audioRecord = null
        }
    }

    fun getLatestJpegBytes(): ByteArray? {
        synchronized(latestJpegLock) {
            return latestJpeg
        }
    }

    // ------------------------------------------------------------------ Encoders

    private fun setupVideoEncoder() {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        var lastError: Exception? = null

        // 1er intento: CBR (tamaño predecible). 2do intento: configuración básica (compatibilidad).
        for (useCbr in listOf(true, false)) {
            var codec: MediaCodec? = null
            try {
                codec = MediaCodec.createEncoderByType(mime)
                val caps = codec.codecInfo.getCapabilitiesForType(mime)
                colorFormat = when {
                    caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) ->
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                    caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) ->
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
                    else -> MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                }

                val format = MediaFormat.createVideoFormat(mime, outWidth, outHeight).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, videoBitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, safeFps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_FRAME_INTERVAL_SEC)
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
                }
                if (useCbr) {
                    val cbrOk = try {
                        caps.encoderCapabilities.isBitrateModeSupported(
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                        )
                    } catch (_: Exception) {
                        false
                    }
                    if (cbrOk) {
                        format.setInteger(
                            MediaFormat.KEY_BITRATE_MODE,
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                        )
                    }
                }

                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                videoEncoder = codec
                return
            } catch (e: Exception) {
                lastError = e
                try {
                    codec?.release()
                } catch (_: Exception) {
                }
            }
        }
        throw lastError ?: IllegalStateException("No se pudo crear el codificador de video")
    }

    private fun setupAudioEncoder() {
        try {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                AUDIO_SAMPLE_RATE,
                1
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, PrefsManager.AUDIO_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            audioEncoder = codec
        } catch (_: Exception) {
            audioEncoder = null
        }
    }

    private fun startAudioCaptureThread() {
        val encoder = audioEncoder ?: return
        val minBuf = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, // enruta solo al auricular si está conectado (CAMCORDER lo ignoraba)
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (_: Exception) {
            null
        } ?: return

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return
        }

        try {
            record.startRecording()
        } catch (_: Exception) {
            record.release()
            return
        }
        audioRecord = record
        audioExpected = true
        val externalMissing = applyPreferredMicrophone(record)

        audioThread = Thread({
            var lastRouteInfoMs = 0L
            val pcmBuf = ByteArray(2048)
            val bufferInfo = MediaCodec.BufferInfo()

            while (isRunning.get()) {
                val read = record.read(pcmBuf, 0, pcmBuf.size)
                if (read > 0) {
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastRouteInfoMs >= 3000L) {
                        lastRouteInfoMs = nowMs
                        publishAudioRoute(record, externalMissing)
                    }
                    val ptsUs = (System.nanoTime() - baseNanoTime) / 1000L
                    try {
                        val inIdx = encoder.dequeueInputBuffer(5000)
                        if (inIdx >= 0) {
                            val inBuf = encoder.getInputBuffer(inIdx)
                            inBuf?.clear()
                            inBuf?.put(pcmBuf, 0, read)
                            encoder.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                        }
                        drainEncoder(encoder, bufferInfo, isVideo = false)
                    } catch (_: Exception) {
                    }
                }
            }
        }, "AudioCaptureThread").apply { start() }
    }

    /**
     * Pide a Android el micrófono elegido (teléfono o auricular/externo).
     * @return true si se pidió "externo" pero no hay ninguno conectado (queda en automático).
     */
    private fun applyPreferredMicrophone(record: AudioRecord): Boolean {
        if (audioInputMode == AudioInputChoice.AUTO || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            val wanted = AudioInputChoice.pickDeviceType(audioInputMode, inputs.map { it.type })
            if (wanted != null) {
                val device = inputs.first { it.type == wanted }
                record.setPreferredDevice(device)
                return false
            }
        } catch (_: Exception) {
        }
        return audioInputMode == AudioInputChoice.EXTERNAL
    }

    /** Publica qué micrófono se está usando de verdad (se muestra en la pantalla de la app). */
    private fun publishAudioRoute(record: AudioRecord, externalMissing: Boolean) {
        var label = "micrófono"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val routed = record.routedDevice
                if (routed != null) label = AudioInputChoice.label(routed.type, routed.productName)
            } catch (_: Exception) {
            }
        }
        val note = if (externalMissing) " (no hay auricular/externo conectado: automático)" else ""
        CameraRecorderService.audioInputInfo.set("Audio: $label$note")
    }

    // ------------------------------------------------------------------ Frame input

    fun submitNv21Frame(nv21: ByteArray, srcWidth: Int, srcHeight: Int) {
        if (!isRunning.get()) return
        synchronized(frameQueueLock) {
            val frameSize = width * height
            val copyY = minOf(frameSize, nv21.size)
            System.arraycopy(nv21, 0, pendingYuv420, 0, copyY)

            var uPos = frameSize
            var vPos = frameSize + (frameSize / 4)
            var uvIdx = srcWidth * srcHeight
            val limit = minOf(nv21.size - 1, uvIdx + (frameSize / 2))
            while (uvIdx + 1 < limit) {
                val vByte = nv21[uvIdx]
                val uByte = nv21[uvIdx + 1]
                if (uPos < frameSize + (frameSize / 4)) {
                    pendingYuv420[uPos++] = uByte
                }
                if (vPos < pendingYuv420.size) {
                    pendingYuv420[vPos++] = vByte
                }
                uvIdx += 2
            }
            hasPendingFrame = true
            frameQueueLock.notify()
        }
    }

    fun submitYuv420Image(image: Image) {
        if (!isRunning.get()) return
        try {
            val w = image.width
            val h = image.height
            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            synchronized(frameQueueLock) {
                copyPlaneToPacked(
                    yPlane.buffer, yPlane.rowStride, yPlane.pixelStride,
                    w, h, pendingYuv420, 0
                )
                val uvW = w / 2
                val uvH = h / 2
                val uOffset = w * h
                val vOffset = uOffset + (uvW * uvH)

                copyPlaneToPacked(
                    uPlane.buffer, uPlane.rowStride, uPlane.pixelStride,
                    uvW, uvH, pendingYuv420, uOffset
                )
                copyPlaneToPacked(
                    vPlane.buffer, vPlane.rowStride, vPlane.pixelStride,
                    uvW, uvH, pendingYuv420, vOffset
                )
                hasPendingFrame = true
                frameQueueLock.notify()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Copia un plano (Y, U o V) a un arreglo compacto. Lee fila por fila con copias en bloque
     * (mucho más rápido que leer byte a byte en un teléfono de gama baja).
     */
    private fun copyPlaneToPacked(
        buf: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        planeW: Int,
        planeH: Int,
        dst: ByteArray,
        dstOffset: Int
    ) {
        val src = buf.duplicate()
        val limit = src.limit()
        var outPos = dstOffset

        if (pixelStride == 1 && rowStride == planeW) {
            val total = planeW * planeH
            val toRead = minOf(total, limit, dst.size - outPos)
            if (toRead > 0) {
                src.position(0)
                src.get(dst, outPos, toRead)
            }
            return
        }

        if (rowScratch.size < rowStride) {
            rowScratch = ByteArray(rowStride)
        }
        val scratch = rowScratch
        val needed = (planeW - 1) * pixelStride + 1

        for (r in 0 until planeH) {
            val rowStart = r * rowStride
            if (rowStart >= limit) break
            val len = minOf(rowStride, limit - rowStart)
            if (len < needed) break
            src.position(rowStart)
            src.get(scratch, 0, len)

            if (pixelStride == 1) {
                val n = minOf(planeW, dst.size - outPos)
                if (n <= 0) return
                System.arraycopy(scratch, 0, dst, outPos, n)
                outPos += n
            } else {
                var idx = 0
                var c = 0
                while (c < planeW && outPos < dst.size) {
                    dst[outPos++] = scratch[idx]
                    idx += pixelStride
                    c++
                }
            }
        }
    }

    // ------------------------------------------------------------------ Video thread

    private fun startVideoEncoderThread() {
        val localWorkYuv = ByteArray(width * height * 3 / 2)
        val nv21ForJpeg = ByteArray(outWidth * outHeight * 3 / 2)

        encoderThread = Thread({
            var nextDueUs = -1L

            while (isRunning.get()) {
                var gotFrame = false
                synchronized(frameQueueLock) {
                    while (isRunning.get() && !hasPendingFrame) {
                        try {
                            frameQueueLock.wait(100)
                        } catch (_: InterruptedException) {
                        }
                    }
                    if (isRunning.get() && hasPendingFrame) {
                        System.arraycopy(pendingYuv420, 0, localWorkYuv, 0, localWorkYuv.size)
                        hasPendingFrame = false
                        gotFrame = true
                    }
                }

                if (!gotFrame || !isRunning.get()) continue

                val ptsUs = (System.nanoTime() - baseNanoTime) / 1000L
                val nowMs = System.currentTimeMillis()

                // Brillo medio para el control automático día/noche (muestreo muy liviano)
                if (nowMs - lastLumaMs >= LUMA_INTERVAL_MS) {
                    lastLumaMs = nowMs
                    latestMeanLuma = computeMeanLuma(localWorkYuv)
                }

                // Vista previa JPEG (app + servidor HTTP), ya con el giro aplicado.
                // Más fluida mientras la app está abierta; independiente del límite de FPS del video.
                val jpegInterval = if (CameraRecorderService.previewActive.get()) {
                    JPEG_INTERVAL_FAST_MS
                } else {
                    JPEG_INTERVAL_SLOW_MS
                }
                if (nowMs - lastJpegEncodeMs >= jpegInterval) {
                    lastJpegEncodeMs = nowMs
                    try {
                        packRotated(localWorkYuv, nv21ForJpeg, MODE_NV21)
                        timestampOverlay?.draw(nv21ForJpeg, nowMs, CameraRecorderService.statusLine.get())
                        jpegStream.reset()
                        val yuvImg = YuvImage(nv21ForJpeg, ImageFormat.NV21, outWidth, outHeight, null)
                        if (yuvImg.compressToJpeg(jpegRect, 70, jpegStream)) {
                            val bytes = jpegStream.toByteArray()
                            synchronized(latestJpegLock) {
                                latestJpeg = bytes
                            }
                        }
                    } catch (_: Exception) {
                    }
                }

                // Limitar a los FPS configurados: si la cámara entrega más frames, se descartan.
                if (nextDueUs >= 0L && ptsUs < nextDueUs - frameIntervalUs / 2) continue
                nextDueUs = if (nextDueUs < 0L || ptsUs - nextDueUs > frameIntervalUs) {
                    ptsUs + frameIntervalUs
                } else {
                    nextDueUs + frameIntervalUs
                }

                // Giro + conversión al formato del codificador en UNA sola pasada
                val isSemiPlanar =
                    colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                packRotated(localWorkYuv, encoderInputYuv, if (isSemiPlanar) MODE_NV12 else MODE_I420)
                timestampOverlay?.draw(encoderInputYuv, nowMs, CameraRecorderService.statusLine.get())

                val encoder = videoEncoder
                if (isRunning.get() && encoder != null) {
                    try {
                        // Forzar keyframe justo al cumplirse los 15 s para cortar el archivo en el momento exacto
                        if (muxerStarted && !syncRequestedForSegment &&
                            ptsUs - segmentStartPtsUs >= SEGMENT_DURATION_US
                        ) {
                            syncRequestedForSegment = true
                            requestSyncFrame(encoder)
                        }

                        val inIdx = encoder.dequeueInputBuffer(0)
                        if (inIdx >= 0) {
                            val inBuf = encoder.getInputBuffer(inIdx)
                            inBuf?.clear()
                            inBuf?.put(encoderInputYuv)
                            encoder.queueInputBuffer(inIdx, 0, encoderInputYuv.size, ptsUs, 0)
                        }
                        val bufferInfo = MediaCodec.BufferInfo()
                        drainEncoder(encoder, bufferInfo, isVideo = true)
                    } catch (_: Exception) {
                    }
                }
            }
        }, "VideoEncoderThread").apply { start() }
    }

    private fun requestSyncFrame(encoder: MediaCodec) {
        try {
            val params = Bundle()
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            encoder.setParameters(params)
        } catch (_: Exception) {
        }
    }

    /** Brillo medio (0..255) muestreando 1 de cada 16 píxeles del plano Y. */
    private fun computeMeanLuma(i420: ByteArray): Int {
        var sum = 0L
        var count = 0
        var row = 0
        while (row < height) {
            var idx = row * width
            var col = 0
            while (col < width) {
                sum += (i420[idx].toInt() and 0xFF)
                idx += 4
                col += 4
                count++
            }
            row += 4
        }
        return if (count > 0) (sum / count).toInt() else -1
    }

    /**
     * Gira (según 'rotation') y convierte el cuadro I420 de origen al formato de salida en una sola pasada:
     *  MODE_I420 = Y + U + V planos, MODE_NV12 = Y + UVUV, MODE_NV21 = Y + VUVU.
     */
    private fun packRotated(src: ByteArray, dst: ByteArray, mode: Int) {
        val frameSize = width * height
        val cw = width / 2
        val ch = height / 2
        val chromaSize = cw * ch

        rotatePlane(src, 0, width, height, dst, 0, 1)
        when (mode) {
            MODE_I420 -> {
                rotatePlane(src, frameSize, cw, ch, dst, frameSize, 1)
                rotatePlane(src, frameSize + chromaSize, cw, ch, dst, frameSize + chromaSize, 1)
            }
            MODE_NV12 -> {
                rotatePlane(src, frameSize, cw, ch, dst, frameSize, 2)
                rotatePlane(src, frameSize + chromaSize, cw, ch, dst, frameSize + 1, 2)
            }
            else -> { // MODE_NV21
                rotatePlane(src, frameSize, cw, ch, dst, frameSize + 1, 2)
                rotatePlane(src, frameSize + chromaSize, cw, ch, dst, frameSize, 2)
            }
        }
    }

    /**
     * Gira un plano de sw x sh bytes y lo escribe en 'dst' desde 'dstOff' con paso 'step'
     * (1 = plano compacto, 2 = intercalado). Con 0° y paso 1 es una copia directa (sin costo extra);
     * 180° es un recorrido secuencial; 90°/270° se hacen por bloques de 32x32 (amigable con el caché).
     */
    private fun rotatePlane(
        src: ByteArray, srcOff: Int, sw: Int, sh: Int,
        dst: ByteArray, dstOff: Int, step: Int
    ) {
        val n = sw * sh
        when (rotation) {
            90 -> { // horario: salida de sh columnas x sw filas. Por bloques para aprovechar el caché
                val outRowBytes = sh * step
                var cb = 0
                while (cb < sh) {
                    val cEnd = minOf(cb + TILE, sh)
                    var rb = 0
                    while (rb < sw) {
                        val rEnd = minOf(rb + TILE, sw)
                        for (c in cb until cEnd) {
                            val sBase = srcOff + (sh - 1 - c) * sw
                            var d = dstOff + c * step + rb * outRowBytes
                            for (r in rb until rEnd) {
                                dst[d] = src[sBase + r]
                                d += outRowBytes
                            }
                        }
                        rb = rEnd
                    }
                    cb = cEnd
                }
            }
            180 -> {
                var d = dstOff
                var s = srcOff + n - 1
                for (i in 0 until n) {
                    dst[d] = src[s]
                    d += step
                    s--
                }
            }
            270 -> { // antihorario: salida de sh columnas x sw filas. Por bloques para aprovechar el caché
                val outRowBytes = sh * step
                var cb = 0
                while (cb < sh) {
                    val cEnd = minOf(cb + TILE, sh)
                    var rb = 0
                    while (rb < sw) {
                        val rEnd = minOf(rb + TILE, sw)
                        for (c in cb until cEnd) {
                            val sBase = srcOff + c * sw + (sw - 1)
                            var d = dstOff + c * step + rb * outRowBytes
                            for (r in rb until rEnd) {
                                dst[d] = src[sBase - r]
                                d += outRowBytes
                            }
                        }
                        rb = rEnd
                    }
                    cb = cEnd
                }
            }
            else -> {
                if (step == 1) {
                    System.arraycopy(src, srcOff, dst, dstOff, n)
                } else {
                    var d = dstOff
                    for (i in 0 until n) {
                        dst[d] = src[srcOff + i]
                        d += step
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ Output / muxer

    private fun drainEncoder(
        encoder: MediaCodec,
        bufferInfo: MediaCodec.BufferInfo,
        isVideo: Boolean
    ) {
        while (true) {
            val outIdx = encoder.dequeueOutputBuffer(bufferInfo, 0)
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                break
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (isVideo) {
                        videoFormatOutput = encoder.outputFormat
                    } else {
                        audioFormatOutput = encoder.outputFormat
                    }
                }
            } else if (outIdx >= 0) {
                val encodedData = encoder.getOutputBuffer(outIdx)
                val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (encodedData != null && !isConfig && bufferInfo.size > 0) {
                    try {
                        synchronized(muxerLock) {
                            handleSampleLocked(encodedData, bufferInfo, isVideo)
                        }
                    } catch (_: Exception) {
                        // Nunca dejar de liberar el buffer de salida (si no, el codificador se bloquea)
                    }
                }
                encoder.releaseOutputBuffer(outIdx, false)
            }
        }
    }

    private fun handleSampleLocked(
        data: ByteBuffer,
        info: MediaCodec.BufferInfo,
        isVideo: Boolean
    ) {
        val isKeyFrame = isVideo && (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

        // Los archivos siempre empiezan en un keyframe de video
        if (isKeyFrame) {
            if (muxerStarted) {
                val elapsedUs = info.presentationTimeUs - segmentStartPtsUs
                if (elapsedUs >= SEGMENT_DURATION_US || approxBytesWritten >= MAX_SEGMENT_BYTES) {
                    rotateSegmentLocked(info.presentationTimeUs)
                }
            } else {
                tryStartMuxerLocked(info.presentationTimeUs)
            }
        }

        if (!muxerStarted) return
        val m = muxer ?: return
        val trackIdx = if (isVideo) videoTrackIndex else audioTrackIndex
        if (trackIdx < 0) return

        // Tiempos relativos al inicio del archivo (empiezan en 0)
        val relativePtsUs = info.presentationTimeUs - segmentStartPtsUs
        if (relativePtsUs < 0L) return // audio anterior al inicio del archivo

        data.position(info.offset)
        data.limit(info.offset + info.size)
        writeInfo.set(info.offset, info.size, relativePtsUs, info.flags)
        m.writeSampleData(trackIdx, data, writeInfo)
        approxBytesWritten += info.size
    }

    private fun tryStartMuxerLocked(initialPtsUs: Long) {
        if (muxerStarted) return
        val vFmt = videoFormatOutput ?: return
        val aFmt = audioFormatOutput

        // Si hay micrófono, esperar a que el codificador de audio informe su formato
        // (así el archivo siempre incluye pista de audio). Con tiempo límite por si el micrófono falla.
        if (audioExpected && aFmt == null) {
            val now = System.nanoTime()
            if (audioWaitStartNs == 0L) audioWaitStartNs = now
            if (now - audioWaitStartNs < AUDIO_WAIT_TIMEOUT_NS) {
                videoEncoder?.let { requestSyncFrame(it) }
                return
            }
        }

        if (!outputDir.exists()) outputDir.mkdirs()
        val fileName = "VID_${fileNameFormatter.format(Date())}.mp4"
        val file = File(outputDir, fileName)

        val newMuxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            videoTrackIndex = newMuxer.addTrack(vFmt)
            audioTrackIndex = if (aFmt != null) newMuxer.addTrack(aFmt) else -1
            newMuxer.start()
        } catch (e: Exception) {
            try {
                newMuxer.release()
            } catch (_: Exception) {
            }
            videoTrackIndex = -1
            audioTrackIndex = -1
            throw e
        }

        currentFile = file
        muxer = newMuxer
        approxBytesWritten = 0L
        segmentStartPtsUs = initialPtsUs
        syncRequestedForSegment = false
        muxerStarted = true
        onStatsUpdated(completedSegments.get(), file.name)
    }

    private fun rotateSegmentLocked(newPtsUs: Long) {
        closeCurrentMuxerLocked()
        tryStartMuxerLocked(newPtsUs)
    }

    private fun closeCurrentMuxerLocked() {
        val finishedFile = currentFile
        if (muxerStarted && muxer != null) {
            try {
                muxer?.stop()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
        }
        muxer = null
        muxerStarted = false
        videoTrackIndex = -1
        audioTrackIndex = -1
        currentFile = null

        if (finishedFile != null && finishedFile.exists() && finishedFile.length() > 1024L) {
            val count = completedSegments.incrementAndGet()
            onStatsUpdated(count, "Guardado: ${finishedFile.name} (${formatSize(finishedFile.length())})")
            onSegmentCompleted(finishedFile)
        }
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB", mb)
    }
}
