package com.keylerperales07.projectmountains.resimdos.runtime

class KeyboardBuffer {
    private val cola = ArrayDeque<Int>()

    // INT 21h entrega las teclas especiales en dos lecturas: 0 y el scan
    private var scanPendiente = -1

    fun pushKey(ascii: Int, scan: Int) {
        cola.addLast(((scan and 0xFF) shl 8) or (ascii and 0xFF))
    }

    fun pushLine(text: String) {
        for (ch in text) {
            val a = Cp437.encode(ch) ?: '?'.code
            pushKey(a, scanFor(a))
        }
        pushKey(ENTER, 0x1C)
    }

    fun poll(): Int? {
        if (scanPendiente >= 0) {
            val s = scanPendiente
            scanPendiente = -1
            return s
        }
        val k = cola.removeFirstOrNull() ?: return null
        if ((k and 0xFF) != 0) return k and 0xFF
        scanPendiente = k shr 8
        return 0
    }

    fun takeKey(): Int? {
        scanPendiente = -1
        return cola.removeFirstOrNull()
    }

    fun peekKey(): Int? = cola.firstOrNull()

    fun isEmpty(): Boolean = cola.isEmpty() && scanPendiente < 0

    fun hasCompleteLine(): Boolean = cola.any { (it and 0xFF) == ENTER }

    fun clear() {
        cola.clear()
        scanPendiente = -1
    }

    companion object {
        const val ENTER = 0x0D

        // scan codes del teclado US de 83 teclas
        private val filas = arrayOf("1234567890-=", "QWERTYUIOP", "ASDFGHJKL;'", "ZXCVBNM,./")
        private val arranque = intArrayOf(0x02, 0x10, 0x1E, 0x2C)

        fun scanFor(ascii: Int): Int {
            if (ascii == ENTER) return 0x1C
            if (ascii == 0x20) return 0x39
            if (ascii == 0x08) return 0x0E
            if (ascii == 0x09) return 0x0F
            if (ascii == 0x1B) return 0x01
            val up = ascii.toChar().uppercaseChar()
            for (i in filas.indices) {
                val pos = filas[i].indexOf(up)
                if (pos >= 0) return arranque[i] + pos
            }
            return 0
        }
    }
}