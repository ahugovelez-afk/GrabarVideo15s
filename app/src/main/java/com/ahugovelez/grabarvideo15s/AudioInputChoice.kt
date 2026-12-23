package com.ahugovelez.grabarvideo15s

import android.media.AudioDeviceInfo

/**
 * Elección del micrófono de grabación.
 *
 *  AUTO     -> Android decide: usa el auricular/micrófono externo si está conectado, si no el del teléfono.
 *  PHONE    -> siempre el micrófono del propio teléfono (aunque haya un auricular conectado).
 *  EXTERNAL -> el auricular con micrófono (cable 3.5 mm) o un micrófono USB si hay uno conectado;
 *              si no hay ninguno, queda en automático.
 */
object AudioInputChoice {
    const val AUTO = 0
    const val PHONE = 1
    const val EXTERNAL = 2

    // Prioridad de dispositivos externos (cable 3.5 mm, USB, entrada de línea)
    private val EXTERNAL_PRIORITY = listOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_LINE_ANALOG
    )

    /** Devuelve el tipo de dispositivo a preferir, o null si hay que dejar que Android decida. */
    fun pickDeviceType(mode: Int, availableTypes: Collection<Int>): Int? = when (mode) {
        PHONE -> if (AudioDeviceInfo.TYPE_BUILTIN_MIC in availableTypes) AudioDeviceInfo.TYPE_BUILTIN_MIC else null
        EXTERNAL -> EXTERNAL_PRIORITY.firstOrNull { it in availableTypes }
        else -> null
    }

    /** Nombre legible del micrófono que está usando realmente la grabación. */
    fun label(type: Int, productName: CharSequence?): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "micrófono del teléfono"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "auricular con micrófono (cable)"
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE -> "micrófono USB" + (productName?.let { " ($it)" } ?: "")
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "entrada de línea"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth"
        else -> productName?.toString() ?: "micrófono externo"
    }
}
