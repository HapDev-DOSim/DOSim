package com.keylerperales07.projectmountains.resimdos.runtime

interface TextScreen {
    val columns: Int
    val rows: Int
    val cursorRow: Int
    val cursorCol: Int

    fun charAt(row: Int, col: Int): Int
    fun attrAt(row: Int, col: Int): Int

    // modo gráfico CGA: 320x200 con índices de color 0..3
    val isGraphics: Boolean get() = false
    fun pixel(x: Int, y: Int): Int = 0
    fun rgb(index: Int): Int = 0
}
