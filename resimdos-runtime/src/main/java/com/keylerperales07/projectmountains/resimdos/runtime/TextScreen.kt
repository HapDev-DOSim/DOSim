package com.keylerperales07.projectmountains.resimdos.runtime

interface TextScreen {
    val columns: Int
    val rows: Int
    val cursorRow: Int
    val cursorCol: Int

    fun charAt(row: Int, col: Int): Int
    fun attrAt(row: Int, col: Int): Int
}