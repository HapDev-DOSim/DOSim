package com.keylerperales07.projectmountains.resimdos.runtime.asm

import com.keylerperales07.projectmountains.resimdos.runtime.TextScreen

// B800:0000, 80x25 celdas de (carácter, atributo)
internal class VideoMemory(private val machine: Machine) : TextScreen {
    override val columns = 80
    override val rows = 25
    override var cursorRow = 0
        private set
    override var cursorCol = 0
        private set

    var mode = 3
        private set

    var activated = false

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
        if (m != 2 && m != 3) return false
        mode = 3
        clear(0x07)
        return true
    }

    fun moveCursor(row: Int, col: Int) {
        cursorRow = row.coerceIn(0, rows - 1)
        cursorCol = col.coerceIn(0, columns - 1)
    }

    fun fill(ch: Int, attr: Int, count: Int) {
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
        machine.memory[cell(cursorRow, cursorCol)] = code.toByte()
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
        var a = attrAt(cursorRow, 0)
        if (a == 0) a = 0x07
        scroll(true, 1, 0, 0, rows - 1, columns - 1, a)
    }

    companion object {
        const val BASE = 0xB8000
    }
}