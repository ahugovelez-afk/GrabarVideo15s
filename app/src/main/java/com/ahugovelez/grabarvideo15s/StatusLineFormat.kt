package com.ahugovelez.grabarvideo15s

/**
 * Formato de la línea de estado que se dibuja bajo la fecha y hora, por ejemplo: "W70% B100%+"
 *   W = WiFi (señal aproximada en %, o "--" si no hay WiFi conectado)
 *   B = Batería (% y un "+" si está cargando)
 */
object StatusLineFormat {

    /**
     * Convierte la señal WiFi (RSSI en dBm) a un porcentaje aproximado:
     * -100 dBm = 0 %, -50 dBm o mejor = 100 %. Es una conversión orientativa, no una medida exacta.
     */
    fun wifiPercent(rssiDbm: Int): Int = (2 * (rssiDbm + 100)).coerceIn(0, 100)

    fun format(wifiPercent: Int?, batteryPercent: Int?, charging: Boolean): String {
        val w = if (wifiPercent == null) "W--" else "W$wifiPercent%"
        val b = if (batteryPercent == null) "B--" else "B$batteryPercent%" + if (charging) "+" else ""
        return "$w $b"
    }
}
