package com.keylerperales07.projectmountains.resimdos.runtime.asm

import com.keylerperales07.projectmountains.resimdos.runtime.ProcessContext

/**
 * Hace lo que haría DOS antes de dar el control a un programa: copia los datos
 * de cada segmento a su lugar, crea el PSP (Program Segment Prefix) con la línea
 * de comandos, instala la tabla de vectores de interrupción y deja los registros
 * listos para la primera instrucción.
 *
 * El PSP ocupa los 256 bytes (16 párrafos) anteriores al programa. En un .COM
 * es el comienzo del mismo segmento, y el programa empieza en 100h; en un .EXE
 * los segmentos del programa vienen justo después (ver AsmParser).
 *
 *   0000h  CD 20          el INT 20h al que vuelve un RETF con el 0 apilado
 *   0002h  palabra        primer párrafo después de la memoria disponible
 *   005Ch  FCB 1          el primer argumento de la línea de comandos
 *   006Ch  FCB 2          el segundo argumento
 *   0080h  longitud, texto de los argumentos, CR (0Dh); es también la DTA inicial
 */
internal class ImageLoader(
    private val machine: Machine,
    private val context: ProcessContext,
    private val files: FcbService
) {

    fun load(image: ProgramImage) {
        installVectors()

        for (segment in image.segments) {
            for (block in segment.dataBlocks) {
                block.bytes.forEachIndexed { index, byte ->
                    machine.writeByte(segment.base, block.offset + index, byte.toInt() and 0xFF)
                }
            }
        }

        buildPsp()
        machine.flags = Machine.IF

        if (image.isExe) startExe(image) else startCom(image)
    }

    /**
     * Las interrupciones que atiende el simulador apuntan al segmento "de ROM" con su
     * número como desplazamiento. Un programa puede reemplazarlas (función 25h) y
     * devolverlas, o encadenar al servicio original saltando a ese vector.
     */
    private fun installVectors() {
        for (number in HOST_INTERRUPTS) {
            machine.writeWord(0, number * 4, number)
            machine.writeWord(0, number * 4 + 2, Machine.HOST_SEGMENT)
        }
    }

    private fun buildPsp() {
        machine.writeByte(PSP_SEGMENT, 0, 0xCD)
        machine.writeByte(PSP_SEGMENT, 1, 0x20)
        machine.writeWord(PSP_SEGMENT, 2, MEMORY_TOP_SEGMENT)

        // DOS deja la cola con un espacio delante (el que separaba el nombre del programa
        // de sus argumentos); la longitud no cuenta el CR final, y el máximo es 126.
        val joined = context.args.joinToString(" ")
        val tail = (if (joined.isEmpty()) "" else " $joined").take(MAX_TAIL)
        machine.writeByte(PSP_SEGMENT, 0x80, tail.length)
        for ((index, ch) in tail.withIndex()) machine.writeByte(PSP_SEGMENT, 0x81 + index, ch.code and 0xFF)
        machine.writeByte(PSP_SEGMENT, 0x81 + tail.length, 0x0D)

        // COMMAND.COM analiza los dos primeros argumentos en los FCB del PSP; aquí se
        // usa la misma función 29h, leyendo la cola que acaba de escribirse.
        val (_, consumed) = files.parseFilename(PSP_SEGMENT, 0x81, PSP_SEGMENT, 0x5C, 0x01)
        files.parseFilename(PSP_SEGMENT, 0x81 + consumed, PSP_SEGMENT, 0x6C, 0x01)
    }

    /**
     * .COM: los cuatro segmentos valen lo mismo (el del PSP), la pila está al final
     * del segmento y en su cima hay un 0000h: un RET desde el nivel principal salta
     * a CS:0000, donde está el INT 20h, y el programa termina.
     */
    private fun startCom(image: ProgramImage) {
        for (register in listOf(RegisterName.CS, RegisterName.DS, RegisterName.ES, RegisterName.SS)) {
            machine.writeRegister(register, image.entrySegment)
        }
        machine.ip = image.entryOffset
        machine.writeRegister(RegisterName.SP, image.stackPointer)
        machine.writeWord(image.stackSegment, image.stackPointer, 0)
    }

    /**
     * .EXE: DS y ES apuntan al PSP (el programa carga su propio segmento de datos),
     * CS:IP es el punto de entrada de END y SS:SP la cima del segmento STACK. No se
     * apila nada: el programa termina con RETF solo si él mismo guardó DS y 0 al empezar.
     */
    private fun startExe(image: ProgramImage) {
        machine.writeRegister(RegisterName.DS, PSP_SEGMENT)
        machine.writeRegister(RegisterName.ES, PSP_SEGMENT)
        machine.writeRegister(RegisterName.CS, image.entrySegment)
        machine.ip = image.entryOffset
        machine.writeRegister(RegisterName.SS, image.stackSegment)
        machine.writeRegister(RegisterName.SP, image.stackPointer)
    }

    companion object {
        /** Segmento del PSP; el primero de un .EXE queda 16 párrafos después. */
        const val PSP_SEGMENT = 0x0100

        /** Tamaño del PSP en párrafos. */
        const val PSP_PARAGRAPHS = 0x10

        /** Fin de la memoria convencional: A000h, donde empieza la de vídeo. */
        const val MEMORY_TOP_SEGMENT = 0xA000

        private const val MAX_TAIL = 126

        /** Las interrupciones con servicio propio: división (0), paso a paso (1), punto de interrupción (3), INTO (4), terminar (20h), DOS (21h), disco (25h, 26h) y residente (27h). */
        private val HOST_INTERRUPTS = listOf(0x00, 0x01, 0x03, 0x04, 0x20, 0x21, 0x25, 0x26, 0x27)
    }
}
