package com.keylerperales07.projectmountains.resimdos.runtime.asm

import java.io.ByteArrayOutputStream

internal class Reubicacion(val off: Int, val seg: Int)

internal class ExeMz(
    val cuerpo: ByteArray,
    val cs: Int,
    val ip: Int,
    val ss: Int,
    val sp: Int,
    val tabla: List<Reubicacion>
)

internal object FormatoMz {
    private const val PAGINA = 512
    private const val CABECERA_FIJA = 0x1C

    fun esMz(b: ByteArray): Boolean = b.size >= CABECERA_FIJA && b[0] == 'M'.code.toByte() && b[1] == 'Z'.code.toByte()

    fun escribir(exe: ExeMz): ByteArray {
        val parrafos = (CABECERA_FIJA + exe.tabla.size * 4 + 15) / 16
        val total = parrafos * 16 + exe.cuerpo.size
        val out = ByteArrayOutputStream()

        fun dw(v: Int) {
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
        }

        // firma, resto, páginas, reubicaciones, cabecera, min, max
        listOf(0x5A4D, total % PAGINA, (total + PAGINA - 1) / PAGINA, exe.tabla.size, parrafos, 0, 0xFFFF)
            .forEach { dw(it) }
        // ss, sp, checksum, ip, cs, tabla, overlay
        listOf(exe.ss, exe.sp, 0, exe.ip, exe.cs, CABECERA_FIJA, 0).forEach { dw(it) }

        for (r in exe.tabla) {
            dw(r.off)
            dw(r.seg)
        }
        while (out.size() < parrafos * 16) out.write(0)
        out.write(exe.cuerpo)
        return out.toByteArray()
    }

    fun leer(b: ByteArray): ExeMz {
        fun u16(i: Int): Int {
            if (i < 0 || i + 1 >= b.size) throw AsmException("Bad EXE header")
            return (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
        }

        if (!esMz(b)) throw AsmException("Bad EXE header")
        val resto = u16(2)
        val paginas = u16(4)
        val inicio = u16(8) * 16
        val fin = paginas * PAGINA - if (resto == 0) 0 else PAGINA - resto
        if (inicio > fin || fin > b.size) throw AsmException("Bad EXE header")

        val tablaEn = u16(0x18)
        val tabla = List(u16(6)) { Reubicacion(u16(tablaEn + it * 4), u16(tablaEn + it * 4 + 2)) }
        return ExeMz(b.copyOfRange(inicio, fin), u16(0x16), u16(0x14), u16(0x0E), u16(0x10), tabla)
    }
}
