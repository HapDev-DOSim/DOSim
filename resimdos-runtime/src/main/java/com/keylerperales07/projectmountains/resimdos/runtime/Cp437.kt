package com.keylerperales07.projectmountains.resimdos.runtime

object Cp437 {
    // 0x01..0x1F: en vídeo salen caritas y flechas, no controles
    private const val CARITAS = "\u0020\u263A\u263B\u2665\u2666\u2663\u2660\u2022\u25D8\u25CB\u25D9\u2642\u2640\u266A\u266B\u263C" +
        "\u25BA\u25C4\u2195\u203C\u00B6\u00A7\u25AC\u21A8\u2191\u2193\u2192\u2190\u221F\u2194\u25B2\u25BC"

    private const val ALTOS =
        "\u00C7\u00FC\u00E9\u00E2\u00E4\u00E0\u00E5\u00E7" +
        "\u00EA\u00EB\u00E8\u00EF\u00EE\u00EC\u00C4\u00C5" +
        "\u00C9\u00E6\u00C6\u00F4\u00F6\u00F2\u00FB\u00F9" +
        "\u00FF\u00D6\u00DC\u00A2\u00A3\u00A5\u20A7\u0192" +
        "\u00E1\u00ED\u00F3\u00FA\u00F1\u00D1\u00AA\u00BA" +
        "\u00BF\u2310\u00AC\u00BD\u00BC\u00A1\u00AB\u00BB" +
        "\u2591\u2592\u2593\u2502\u2524\u2561\u2562\u2556" +
        "\u2555\u2563\u2551\u2557\u255D\u255C\u255B\u2510" +
        "\u2514\u2534\u252C\u251C\u2500\u253C\u255E\u255F" +
        "\u255A\u2554\u2569\u2566\u2560\u2550\u256C\u2567" +
        "\u2568\u2564\u2565\u2559\u2558\u2552\u2553\u256B" +
        "\u256A\u2518\u250C\u2588\u2584\u258C\u2590\u2580" +
        "\u03B1\u00DF\u0393\u03C0\u03A3\u03C3\u00B5\u03C4" +
        "\u03A6\u0398\u03A9\u03B4\u221E\u03C6\u03B5\u2229" +
        "\u2261\u00B1\u2265\u2264\u2320\u2321\u00F7\u2248" +
        "\u00B0\u2219\u00B7\u221A\u207F\u00B2\u25A0\u00A0"

    private val aUnicode = CharArray(256)
    private val deUnicode = HashMap<Char, Int>()

    init {
        for (i in 0 until 32) aUnicode[i] = CARITAS[i]
        for (i in 32 until 127) aUnicode[i] = i.toChar()
        aUnicode[127] = '\u2302'
        for (i in 0 until 128) aUnicode[128 + i] = ALTOS[i]

        for (i in 255 downTo 0) deUnicode[aUnicode[i]] = i
    }

    // dos-vga.ttf es una fuente "Win": el glifo de cada byte 437 está donde lo pondría Windows-1252
    private const val VENTANA = "\u20AC\u0081\u201A\u0192\u201E\u2026\u2020\u2021\u02C6\u2030\u0160\u2039\u0152\u008D\u008E\u008F\u0090\u2018\u2019\u201C\u201D\u2022\u2013\u2014\u02DC\u2122\u0161\u203A\u0153\u009D\u009E\u0178"

    fun glyph(code: Int): Char {
        val b = code and 0xFF
        if (b < 0x80 || b >= 0xA0) return b.toChar()
        return VENTANA[b - 0x80]
    }

    fun encode(ch: Char): Int? {
        if (ch.code in 32..126) return ch.code
        return deUnicode[ch]
    }
}
