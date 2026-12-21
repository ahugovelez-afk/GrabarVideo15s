package com.ahugovelez.grabarvideo15s

import kotlin.math.abs

/**
 * Controlador de brillo automático día/noche.
 *
 * Mide el brillo medio (luma 0..255) de la imagen y corrige poco a poco la compensación de
 * exposición (EV) de la cámara:
 *  - De noche (imagen oscura) sube la compensación -> la imagen se ilumina.
 *  - Al amanecer (imagen clara) la baja de nuevo -> la imagen se oscurece y no se quema.
 *
 * Se llama una vez por segundo. Usa suavizado y una zona muerta para que no parpadee ni oscile.
 */
class AutoBrightnessController(
    private val targetLuma: Int = 110,
    private val deadband: Int = 16
) {
    /** Desplazamiento actual (en pasos de compensación de exposición) sumado al EV del usuario. */
    var offset: Int = 0
        private set

    private var smoothedLuma = -1f

    fun reset() {
        offset = 0
        smoothedLuma = -1f
    }

    /**
     * @return true si el desplazamiento cambió y hay que aplicar un nuevo EV a la cámara.
     */
    fun update(luma: Int, minOffset: Int, maxOffset: Int): Boolean {
        if (luma < 0) return false
        smoothedLuma = if (smoothedLuma < 0f) luma.toFloat() else smoothedLuma * 0.5f + luma * 0.5f

        val error = targetLuma - smoothedLuma
        var step = 0
        if (abs(error) > deadband) {
            val mag = abs(error)
            step = when {
                mag > 60f -> 3
                mag > 35f -> 2
                else -> 1
            }
            if (error < 0f) step = -step
        }

        val lo = minOf(minOffset, maxOffset)
        val hi = maxOf(minOffset, maxOffset)
        val newOffset = (offset + step).coerceIn(lo, hi)
        val changed = newOffset != offset
        offset = newOffset
        return changed
    }
}

/**
 * Detecta cuándo es "noche cerrada" para fijar el ISO al máximo, y cuándo vuelve el día.
 *
 *  - ENTRA en modo noche cuando el control de brillo ya agotó la compensación de exposición (EV al tope)
 *    y la imagen sigue por debajo del objetivo (luma < darkLuma) durante 'enterTicks' segundos seguidos.
 *    Es decir: el modo automático normal ya no logra iluminar más la escena.
 *  - SALE cuando, con el ISO al máximo, la imagen supera exitLuma durante 'exitTicks' segundos (amanece).
 *    La diferencia entre darkLuma (100) y exitLuma (130) evita que entre y salga todo el tiempo.
 */
class NightModeDetector(
    private val darkLuma: Int = 100,
    private val exitLuma: Int = 130,
    private val enterTicks: Int = 3,
    private val exitTicks: Int = 2
) {
    var isNight: Boolean = false
        private set

    private var count = 0

    fun reset() {
        isNight = false
        count = 0
    }

    /**
     * @param boostExhausted true si el EV ya está en su máximo (el modo automático no puede iluminar más)
     * @return true si el modo cambió (entró o salió de la noche).
     */
    fun update(luma: Int, boostExhausted: Boolean): Boolean {
        if (luma < 0) return false
        if (!isNight) {
            count = if (boostExhausted && luma < darkLuma) count + 1 else 0
            if (count >= enterTicks) {
                isNight = true
                count = 0
                return true
            }
        } else {
            count = if (luma > exitLuma) count + 1 else 0
            if (count >= exitTicks) {
                isNight = false
                count = 0
                return true
            }
        }
        return false
    }
}
