package com.ahugovelez.grabarvideo15s

import android.content.Context

object PrefsManager {
    // v2: archivo de preferencias nuevo para que, al actualizar la app, se apliquen los
    // nuevos valores por defecto livianos y no los guardados por la versión anterior.
    private const val PREFS_NAME = "grabar_video_15s_prefs_v2"

    const val DEFAULT_WIDTH = 640
    const val DEFAULT_HEIGHT = 480
    const val DEFAULT_FPS = 24
    const val DEFAULT_QUALITY_PERCENT = 25

    // Audio AAC mono (se usa en el codificador y en la estimación de tamaño)
    const val AUDIO_BITRATE = 64_000
    const val SEGMENT_SECONDS = 15

    fun getWidth(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt("width", DEFAULT_WIDTH)

    fun getHeight(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt("height", DEFAULT_HEIGHT)

    fun getFps(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt("fps", DEFAULT_FPS)

    fun getIso(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString("iso", "auto") ?: "auto"

    fun isManualIsoEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean("manual_iso_enabled", false)

    fun getManualIsoValue(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt("manual_iso_value", 400)

    // Tiempo de exposición manual en milisegundos (ms) -> se convierte a ns para Camera2
    fun isManualExposureEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean("manual_exposure_enabled", false)

    fun getManualExposureMs(context: Context): Float =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getFloat("manual_exposure_ms", 16.0f)

    // Duración mínima de fotograma en milisegundos (ms) -> se convierte a ns para Camera2
    fun isManualFrameDurationEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean("manual_frame_duration_enabled", false)

    fun getManualFrameDurationMs(context: Context): Float =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getFloat("manual_frame_duration_ms", 33.3f)

    fun getExposureStep(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt("exposure_step", 0)

    fun getQualityPercent(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt("quality_percent", DEFAULT_QUALITY_PERCENT)

    // Giro del video en grados horarios: 0, 90, 180 o 270
    fun getRotation(context: Context): Int {
        val r = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt("rotation", 0)
        return when (r) {
            90, 180, 270 -> r
            else -> 0
        }
    }

    fun setRotation(context: Context, degrees: Int) {
        val normalized = ((degrees % 360) + 360) % 360
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt("rotation", normalized).apply()
    }

    // Micrófono de grabación: 0 = automático, 1 = solo teléfono, 2 = auricular/externo
    fun getAudioInput(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt("audio_input", AudioInputChoice.AUTO)
            .let { if (it == AudioInputChoice.PHONE || it == AudioInputChoice.EXTERNAL) it else AudioInputChoice.AUTO }

    fun saveAudioInput(context: Context, mode: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt("audio_input", mode).apply()
    }

    // Fecha y hora dentro del video (siempre arriba)
    const val DEFAULT_TIMESTAMP_SIZE = 3   // 1 (muy pequeña) .. 6 (enorme)

    fun isTimestampEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean("timestamp_enabled", true)

    /** 0 = izquierda, 1 = derecha */
    fun getTimestampAlign(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt("timestamp_align", 0).let {
            if (it == 1) 1 else 0
        }

    fun getTimestampSize(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt("timestamp_size", DEFAULT_TIMESTAMP_SIZE)
            .coerceIn(TimestampOverlay.MIN_SCALE, TimestampOverlay.MAX_SCALE)

    // Segunda línea con WiFi (W) y batería (B), bajo la fecha y hora
    fun isStatusLineEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean("status_line_enabled", true)

    fun saveTimestamp(context: Context, enabled: Boolean, align: Int, size: Int, statusLine: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean("timestamp_enabled", enabled)
            .putBoolean("status_line_enabled", statusLine)
            .putInt("timestamp_align", if (align == 1) 1 else 0)
            .putInt("timestamp_size", size.coerceIn(TimestampOverlay.MIN_SCALE, TimestampOverlay.MAX_SCALE))
            .apply()
    }

    // Brillo automático día/noche (sube de noche, baja de día)
    fun isAutoBrightness(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean("auto_brightness", true)

    fun isServiceEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean("service_enabled", true)

    fun setServiceEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean("service_enabled", enabled).apply()
    }

    fun saveSettings(
        context: Context,
        width: Int,
        height: Int,
        fps: Int,
        iso: String,
        exposureStep: Int,
        qualityPercent: Int,
        manualIsoEnabled: Boolean,
        manualIsoValue: Int,
        manualExposureEnabled: Boolean,
        manualExposureMs: Float,
        manualFrameDurationEnabled: Boolean,
        manualFrameDurationMs: Float,
        autoBrightness: Boolean
    ) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt("width", width)
            .putInt("height", height)
            .putInt("fps", fps)
            .putString("iso", iso)
            .putInt("exposure_step", exposureStep)
            .putInt("quality_percent", qualityPercent)
            .putBoolean("manual_iso_enabled", manualIsoEnabled)
            .putInt("manual_iso_value", manualIsoValue)
            .putBoolean("manual_exposure_enabled", manualExposureEnabled)
            .putFloat("manual_exposure_ms", manualExposureMs)
            .putBoolean("manual_frame_duration_enabled", manualFrameDurationEnabled)
            .putFloat("manual_frame_duration_ms", manualFrameDurationMs)
            .putBoolean("auto_brightness", autoBrightness)
            .apply()
    }

    /**
     * Calidad (1..100) -> bitrate de video en bits/s. Tamaños aproximados por video de 15 s
     * (video + audio):
     *   1%  -> 0.36 Mbps (~0.8 MB)
     *  25%  -> 1.73 Mbps (~3.2 MB)   <- valor por defecto
     *  50%  -> 3.15 Mbps (~5.8 MB)
     * 100%  -> 6.00 Mbps (~10.8 MB)
     */
    fun computeSafeVideoBitrate(qualityPercent: Int): Int {
        val minBitrate = 300_000     // 0.3 Mbps
        val maxBitrate = 6_000_000   // 6.0 Mbps
        val clamped = qualityPercent.coerceIn(1, 100)
        return minBitrate + ((maxBitrate - minBitrate) * (clamped / 100.0)).toInt()
    }

    /** Tamaño aproximado (MB) de un video de 15 s: video + audio. */
    fun estimateMbPerSegment(videoBitrate: Int): Double {
        val totalBps = videoBitrate + AUDIO_BITRATE
        return (totalBps.toDouble() * SEGMENT_SECONDS) / (8.0 * 1024.0 * 1024.0)
    }
}
