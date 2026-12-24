package com.ahugovelez.grabarvideo15s

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Dibuja la fecha y hora ("2026-12-21 23:45:10") sobre el plano de brillo (Y) del cuadro,
 * siempre en la parte de ARRIBA, alineada a la izquierda o a la derecha. Opcionalmente agrega
 * una segunda línea con el estado ("W70% B100%": WiFi y batería).
 *
 * Por qué no resta fluidez:
 *  - No usa Canvas ni Bitmap: escribe directamente en el buffer que va al codificador.
 *  - El texto (con su borde negro) se genera UNA vez por segundo en un arreglo pequeño.
 *  - En cada cuadro solo se copian unos pocos miles de bytes (frente a ~460.000 del cuadro).
 *  - Solo toca el plano Y, que en los tres formatos de salida está al principio del buffer,
 *    por eso funciona igual con cualquier giro y formato del codificador.
 *
 * Usar siempre desde un único hilo (el del codificador).
 */
class TimestampOverlay(
    private val frameWidth: Int,
    private val frameHeight: Int,
    requestedScale: Int,
    private val alignRight: Boolean,
    private val showStatusLine: Boolean = false
) {
    companion object {
        const val MIN_SCALE = 1
        const val MAX_SCALE = 6

        private const val TEXT_LEN = 19          // "AAAA-MM-DD HH:MM:SS"
        private const val GLYPH_W = 5
        private const val GLYPH_H = 7
        private const val CELL_W = GLYPH_W + 1   // 5 columnas de glifo + 1 de separación

        // Fuente 5x7: cada fila es un número de 5 bits (bit 4 = columna izquierda)
        private fun glyphRows(ch: Char): IntArray = when (ch) {
            '0' -> intArrayOf(0b01110, 0b10001, 0b10011, 0b10101, 0b11001, 0b10001, 0b01110)
            '1' -> intArrayOf(0b00100, 0b01100, 0b00100, 0b00100, 0b00100, 0b00100, 0b01110)
            '2' -> intArrayOf(0b01110, 0b10001, 0b00001, 0b00010, 0b00100, 0b01000, 0b11111)
            '3' -> intArrayOf(0b11110, 0b00001, 0b00001, 0b01110, 0b00001, 0b00001, 0b11110)
            '4' -> intArrayOf(0b00010, 0b00110, 0b01010, 0b10010, 0b11111, 0b00010, 0b00010)
            '5' -> intArrayOf(0b11111, 0b10000, 0b11110, 0b00001, 0b00001, 0b10001, 0b01110)
            '6' -> intArrayOf(0b00110, 0b01000, 0b10000, 0b11110, 0b10001, 0b10001, 0b01110)
            '7' -> intArrayOf(0b11111, 0b00001, 0b00010, 0b00100, 0b01000, 0b01000, 0b01000)
            '8' -> intArrayOf(0b01110, 0b10001, 0b10001, 0b01110, 0b10001, 0b10001, 0b01110)
            '9' -> intArrayOf(0b01110, 0b10001, 0b10001, 0b01111, 0b00001, 0b00010, 0b01100)
            'W' -> intArrayOf(0b10001, 0b10001, 0b10001, 0b10101, 0b10101, 0b11011, 0b10001)
            'B' -> intArrayOf(0b11110, 0b10001, 0b10001, 0b11110, 0b10001, 0b10001, 0b11110)
            '%' -> intArrayOf(0b11000, 0b11001, 0b00010, 0b00100, 0b01000, 0b10011, 0b00011)
            '+' -> intArrayOf(0, 0b00100, 0b00100, 0b11111, 0b00100, 0b00100, 0)
            '-' -> intArrayOf(0, 0, 0, 0b11111, 0, 0, 0)
            ':' -> intArrayOf(0, 0b00100, 0b00100, 0, 0b00100, 0b00100, 0)
            else -> intArrayOf(0, 0, 0, 0, 0, 0, 0)
        }

        private fun outlineFor(scale: Int) = (scale + 1) / 2
        private fun marginFor(scale: Int) = maxOf(4, scale * 2)
        private fun stampWidthFor(scale: Int) = (TEXT_LEN * CELL_W - 1) * scale + 2 * outlineFor(scale)
        private fun lineGapFor(scale: Int) = 2 * scale
        private fun stampHeightFor(scale: Int, lines: Int) =
            lines * GLYPH_H * scale + (lines - 1) * lineGapFor(scale) + 2 * outlineFor(scale)
    }

    private val scale: Int
    private val outline: Int
    private val stampW: Int
    private val stampH: Int
    private val x0: Int
    private val y0: Int
    private val fits: Boolean

    private val mask: ByteArray
    private val tmp: ByteArray
    private val stamp: ByteArray

    private val whiteY: Byte = 235.toByte()
    private val blackY: Byte = 16

    private var lastSecond = -1L
    private var lastStatus = ""
    private val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val date = Date()

    init {
        // Reducir el tamaño si el texto no entra en el ancho del video
        var s = requestedScale.coerceIn(MIN_SCALE, MAX_SCALE)
        while (s > MIN_SCALE && stampWidthFor(s) + 2 * marginFor(s) > frameWidth) s--
        scale = s
        outline = outlineFor(s)
        stampW = stampWidthFor(s)
        stampH = stampHeightFor(s, if (showStatusLine) 2 else 1)

        val margin = marginFor(s)
        fits = stampW <= frameWidth && stampH + margin <= frameHeight
        x0 = if (alignRight) {
            (frameWidth - stampW - margin).coerceAtLeast(0)
        } else {
            margin.coerceAtMost(frameWidth - stampW).coerceAtLeast(0)
        }
        y0 = margin

        val size = if (fits) stampW * stampH else 0
        mask = ByteArray(size)
        tmp = ByteArray(size)
        stamp = ByteArray(size)
    }

    /** Dibuja el sello sobre el plano Y (inicio de [y]); 'y' tiene filas de frameWidth bytes. */
    fun draw(y: ByteArray, nowMs: Long, statusText: String = "") {
        if (!fits) return
        val second = nowMs / 1000L
        val status = if (showStatusLine) statusText else ""
        if (second != lastSecond || status != lastStatus) {
            lastSecond = second
            lastStatus = status
            render(nowMs, status)
        }

        var src = 0
        for (r in 0 until stampH) {
            var d = (y0 + r) * frameWidth + x0
            for (c in 0 until stampW) {
                val v = stamp[src++]
                if (v.toInt() != 0) y[d] = v
                d++
            }
        }
    }

    /** Escribe 'text' en la máscara con la fuente 5x7 ampliada, desde (originX, originY). */
    private fun drawText(text: String, originX: Int, originY: Int = outline) {
        for (i in 0 until minOf(text.length, TEXT_LEN)) {
            val rows = glyphRows(text[i])
            for (gy in 0 until GLYPH_H) {
                val bits = rows[gy]
                if (bits == 0) continue
                for (gx in 0 until GLYPH_W) {
                    if ((bits shr (GLYPH_W - 1 - gx)) and 1 == 0) continue
                    val px = originX + (i * CELL_W + gx) * scale
                    val py = originY + gy * scale
                    for (dy in 0 until scale) {
                        val base = (py + dy) * stampW + px
                        for (dx in 0 until scale) mask[base + dx] = 1
                    }
                }
            }
        }
    }

    /** Genera el texto con su borde negro (una vez por segundo, o cuando cambia el estado). */
    private fun render(nowMs: Long, status: String) {
        date.time = nowMs
        val text = formatter.format(date)

        java.util.Arrays.fill(mask, 0.toByte())
        drawText(text, outline)

        if (showStatusLine && status.isNotEmpty()) {
            val shown = status.take(TEXT_LEN)
            // La 2ª línea se alinea al mismo lado que la fecha
            val startX = if (alignRight) outline + (TEXT_LEN - shown.length) * CELL_W * scale else outline
            drawText(shown, startX, outline + GLYPH_H * scale + lineGapFor(scale))
        }

        // Borde: dilatación del texto, horizontal y luego vertical (barato)
        for (r in 0 until stampH) {
            val base = r * stampW
            for (c in 0 until stampW) {
                var hit = false
                var k = maxOf(0, c - outline)
                val to = minOf(stampW - 1, c + outline)
                while (k <= to) {
                    if (mask[base + k].toInt() != 0) {
                        hit = true
                        break
                    }
                    k++
                }
                tmp[base + c] = if (hit) 1 else 0
            }
        }
        for (c in 0 until stampW) {
            for (r in 0 until stampH) {
                val idx = r * stampW + c
                if (mask[idx].toInt() != 0) {
                    stamp[idx] = whiteY
                    continue
                }
                var hit = false
                var k = maxOf(0, r - outline)
                val to = minOf(stampH - 1, r + outline)
                while (k <= to) {
                    if (tmp[k * stampW + c].toInt() != 0) {
                        hit = true
                        break
                    }
                    k++
                }
                stamp[idx] = if (hit) blackY else 0
            }
        }
    }
}
