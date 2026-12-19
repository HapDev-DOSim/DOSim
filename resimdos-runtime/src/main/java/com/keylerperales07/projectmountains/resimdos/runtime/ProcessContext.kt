package com.keylerperales07.projectmountains.resimdos.runtime

import com.keylerperales07.projectmountains.resimdos.runtime.shell.ShellContext

/**
 * Lo que recibe un [VirtualProgram] al ejecutarse: sus argumentos,
 * la sesión de shell activa (para leer/escribir en la misma unidad
 * y directorio que el usuario), un canal de salida para imprimir
 * en la consola virtual y, para los programas que leen teclas, el
 * búfer de teclado donde la consola deposita lo que escribe el usuario.
 */
class ProcessContext(
    val args: List<String>,
    val shellContext: ShellContext
) {
    private val outputLines = mutableListOf<String>()

    private var deliveredLines = 0

    private var prompt = ""

    val keyboard = KeyboardBuffer()

    // la pone el programa al tocar el vídeo; entonces la consola pasa a celdas
    var screen: TextScreen? = null

    fun writeLine(line: String) {
        outputLines.add(line)
    }

    fun collectedOutput(): List<String> = outputLines

    // lo que el programa imprimió desde la última consulta
    fun takeNewLines(): List<String> {
        val fresh = outputLines.subList(deliveredLines, outputLines.size).toList()
        deliveredLines = outputLines.size
        return fresh
    }

    fun offerPrompt(text: String) {
        prompt = text
    }

    fun takePrompt(): String {
        val text = prompt
        prompt = ""
        return text
    }
}