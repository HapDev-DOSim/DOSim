package com.keylerperales07.projectmountains.resimdos.runtime.asm

import com.keylerperales07.projectmountains.resimdos.runtime.TextScreen

// B800:0000. Texto: 80x25 celdas de (carácter, atributo). Modo 4: 320x200 a 2 bits por píxel,
// filas pares desde B800:0000 e impares desde B800:2000
internal class VideoMemory(private val machine: Machine) : TextScreen {
    override var columns = 80
        private set
    override val rows = 25
    override var cursorRow = 0
        private set
    override var cursorCol = 0
        private set

    var mode = 3
        private set

    var activated = false

    // selección de color de la CGA: paleta 0 (verde, rojo, marrón) o 1 (cian, magenta, blanco)
    private var palette = 1
    private var background = 0

    override val isGraphics: Boolean get() = mode == 4

    init {
        clear(0x07)
    }

    fun inUse(): Boolean = activated || machine.videoTouched

    private fun cell(r: Int, c: Int): Int = BASE + (r * columns + c) * 2

    override fun charAt(row: Int, col: Int): Int = machine.memory[cell(row, col)].toInt() and 0xFF

    override fun attrAt(row: Int, col: Int): Int = machine.memory[cell(row, col) + 1].toInt() and 0xFF

    fun clear(attr: Int) {
        for (i in 0 until columns * rows) {
            machine.memory[BASE + i * 2] = 0x20
            machine.memory[BASE + i * 2 + 1] = attr.toByte()
        }
        cursorRow = 0
        cursorCol = 0
    }

    fun setMode(m: Int): Boolean {
        if (m == 2 || m == 3) {
            mode = 3
            columns = 80
            clear(0x07)
            return true
        }
        if (m != 4) return false
        mode = 4
        columns = 40
        palette = 1
        background = 0
        for (i in 0 until 0x4000) machine.memory[BASE + i] = 0
        cursorRow = 0
        cursorCol = 0
        return true
    }

    fun moveCursor(row: Int, col: Int) {
        cursorRow = row.coerceIn(0, rows - 1)
        cursorCol = col.coerceIn(0, columns - 1)
    }

    // ---- gráficos

    override fun pixel(x: Int, y: Int): Int {
        val addr = BASE + ((y and 1) shl 13) + (y shr 1) * 80 + (x shr 2)
        return (machine.memory[addr].toInt() shr (6 - 2 * (x and 3))) and 3
    }

    fun plot(x: Int, y: Int, color: Int, xor: Boolean) {
        if (x < 0 || y < 0 || x >= 320 || y >= 200) return
        val addr = BASE + ((y and 1) shl 13) + (y shr 1) * 80 + (x shr 2)
        val shift = 6 - 2 * (x and 3)
        val old = machine.memory[addr].toInt()
        val c = if (xor) ((old shr shift) and 3) xor (color and 3) else color and 3
        machine.memory[addr] = ((old and (3 shl shift).inv()) or (c shl shift)).toByte()
    }

    fun selectColors(group: Int, value: Int) {
        if (group == 0) background = value and 0x0F else palette = value and 1
    }

    override fun rgb(index: Int): Int {
        if (index == 0) return CGA[background]
        val set = if (palette == 0) PALETA0 else PALETA1
        return CGA[set[index - 1]]
    }

    // texto en modo gráfico: el glifo se pinta en el mapa de bits; BL manda color y bit 7 = XOR
    private fun drawGlyph(code: Int, col: Int, row: Int, spec: Int) {
        val xor = (spec and 0x80) != 0
        val color = spec and 3
        for (y in 0 until 8) {
            val bits = Font8x8.row(code, y)
            for (x in 0 until 8) {
                val on = (bits shr (7 - x)) and 1
                if (xor && on == 0) continue
                plot(col * 8 + x, row * 8 + y, if (on == 1) color else 0, xor)
            }
        }
    }

    // INT 10h/09h y 0Ah: escribe desde el cursor sin moverlo; attr < 0 deja el atributo (o usa blanco en gráfico)
    fun fill(ch: Int, attr: Int, count: Int) {
        if (isGraphics) {
            var i = cursorRow * columns + cursorCol
            var left = count
            while (left > 0 && i < columns * rows) {
                drawGlyph(ch, i % columns, i / columns, if (attr < 0) 3 else attr)
                i++
                left--
            }
            return
        }
        var i = cursorRow * columns + cursorCol
        var left = count
        while (left > 0 && i < columns * rows) {
            machine.memory[BASE + i * 2] = ch.toByte()
            if (attr >= 0) machine.memory[BASE + i * 2 + 1] = attr.toByte()
            i++
            left--
        }
    }

    fun scroll(up: Boolean, n: Int, top: Int, left: Int, bottom: Int, right: Int, attr: Int) {
        val b = minOf(bottom, rows - 1)
        val rt = minOf(right, columns - 1)
        if (top > b || left > rt) return
        if (isGraphics) {
            scrollPixels(up, n, top, left, b, rt, attr and 3)
            return
        }

        val alto = b - top + 1
        val bytes = (rt - left + 1) * 2
        val lines = if (n == 0 || n > alto) alto else n

        if (lines < alto && up) {
            for (r in top..(b - lines)) System.arraycopy(machine.memory, cell(r + lines, left), machine.memory, cell(r, left), bytes)
        }
        if (lines < alto && !up) {
            for (r in b downTo (top + lines)) System.arraycopy(machine.memory, cell(r - lines, left), machine.memory, cell(r, left), bytes)
        }

        val first = if (up) b - lines + 1 else top
        for (r in first until first + lines) {
            for (c in left..rt) {
                machine.memory[cell(r, c)] = 0x20
                machine.memory[cell(r, c) + 1] = attr.toByte()
            }
        }
    }

    private fun scrollPixels(up: Boolean, n: Int, top: Int, left: Int, bottom: Int, right: Int, color: Int) {
        val alto = bottom - top + 1
        val lines = if (n == 0 || n > alto) alto else n
        val x0 = left * 8
        val x1 = (right + 1) * 8 - 1
        val y0 = top * 8
        val y1 = (bottom + 1) * 8 - 1
        val shift = lines * 8

        if (shift < y1 - y0 + 1) {
            val rows = if (up) y0..(y1 - shift) else (y1 downTo (y0 + shift))
            for (y in rows) {
                val from = if (up) y + shift else y - shift
                for (x in x0..x1) plot(x, y, pixel(x, from), false)
            }
        }
        val first = if (up) y1 - shift + 1 else y0
        for (y in maxOf(first, y0)..minOf(first + shift - 1, y1)) {
            for (x in x0..x1) plot(x, y, color, false)
        }
    }

    // modo teletipo: en texto no toca el atributo de la celda; en gráfico dibuja con el color 3
    fun teletype(code: Int) {
        when (code) {
            0x07 -> return
            0x08 -> {
                if (cursorCol > 0) cursorCol--
                return
            }
            0x09 -> {
                do {
                    put(0x20)
                } while (cursorCol % 8 != 0)
                return
            }
            0x0A -> {
                lineFeed()
                return
            }
            0x0D -> {
                cursorCol = 0
                return
            }
        }
        put(code)
    }

    private fun put(code: Int) {
        if (isGraphics) {
            drawGlyph(code, cursorCol, cursorRow, 3)
        } else {
            machine.memory[cell(cursorRow, cursorCol)] = code.toByte()
        }
        cursorCol++
        if (cursorCol < columns) return
        cursorCol = 0
        lineFeed()
    }

    private fun lineFeed() {
        if (cursorRow < rows - 1) {
            cursorRow++
            return
        }
        if (isGraphics) {
            scrollPixels(true, 1, 0, 0, rows - 1, columns - 1, 0)
            return
        }
        var a = attrAt(cursorRow, 0)
        if (a == 0) a = 0x07
        scroll(true, 1, 0, 0, rows - 1, columns - 1, a)
    }

    companion object {
        const val BASE = 0xB8000

        private val PALETA0 = intArrayOf(10, 12, 14)
        private val PALETA1 = intArrayOf(11, 13, 15)

        private val CGA = intArrayOf(
            0xFF000000.toInt(), 0xFF0000AA.toInt(), 0xFF00AA00.toInt(), 0xFF00AAAA.toInt(),
            0xFFAA0000.toInt(), 0xFFAA00AA.toInt(), 0xFFAA5500.toInt(), 0xFFAAAAAA.toInt(),
            0xFF555555.toInt(), 0xFF5555FF.toInt(), 0xFF55FF55.toInt(), 0xFF55FFFF.toInt(),
            0xFFFF5555.toInt(), 0xFFFF55FF.toInt(), 0xFFFFFF55.toInt(), 0xFFFFFFFF.toInt()
        )
    }
}
