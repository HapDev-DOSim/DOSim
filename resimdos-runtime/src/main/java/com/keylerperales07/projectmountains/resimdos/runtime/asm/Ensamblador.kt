package com.keylerperales07.projectmountains.resimdos.runtime.asm

internal class Ensamblador(private val incluir: (String) -> String?) {
    fun ensamblar(fuente: String, exe: Boolean): ByteArray {
        var medidas = IntArray(contarInstrucciones(fuente, exe)) { 1 }

        // las etiquetas se mueven cuando crece una instrucción; solo crecen, así que termina
        while (true) {
            val img = parsear(fuente, exe, medidas)
            val nuevas = medidas.copyOf()
            for (ins in instrucciones(img)) {
                nuevas[ins.orden] = maxOf(nuevas[ins.orden], Codificador(ins, false).emitir().bytes.size)
            }
            if (nuevas.contentEquals(medidas)) return generar(img)
            medidas = nuevas
        }
    }

    private fun contarInstrucciones(fuente: String, exe: Boolean): Int =
        instrucciones(parsear(fuente, exe, null)).size

    // con exe el PSP queda "antes" del cero para que los segmentos salgan relativos
    private fun parsear(fuente: String, exe: Boolean, medidas: IntArray?): ProgramImage {
        val carga = if (exe) -ImageLoader.PSP_PARAGRAPHS else 0
        return AsmParser(exe, carga, incluir, medidas).parse(fuente)
    }

    private fun instrucciones(img: ProgramImage) = img.segments.flatMap { it.instructions.values }

    private fun generar(img: ProgramImage): ByteArray {
        val largo = img.segments.maxOf { it.base * 16 + it.size }
        val mem = ByteArray(largo)
        val tabla = ArrayList<Reubicacion>()

        for (s in img.segments) {
            val origen = s.base * 16
            for (d in s.dataBlocks) {
                d.bytes.copyInto(mem, origen + d.offset)
                d.reubicar.forEach { tabla.add(Reubicacion(d.offset + it, s.base)) }
            }
            for (ins in s.instructions.values) {
                val c = Codificador(ins, true).emitir()
                val en = origen + ins.address
                mem.fill(NOP, en, en + ins.length)
                c.bytes.copyInto(mem, en)
                c.reubicar.forEach { tabla.add(Reubicacion(ins.address + it, s.base)) }
            }
        }

        if (img.isExe) {
            val exe = ExeMz(mem, img.entrySegment, img.entryOffset, img.stackSegment, img.stackPointer, tabla)
            return FormatoMz.escribir(exe)
        }
        if (tabla.isNotEmpty()) throw AsmException("Segment reference in .COM")
        return mem.copyOfRange(img.entryOffset, maxOf(largo, img.entryOffset))
    }

    private companion object {
        const val NOP: Byte = 0x90.toByte()
    }
}
