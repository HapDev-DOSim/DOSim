package com.keylerperales07.projectmountains.resimdos.runtime.asm

// lee de la memoria viva, así el código que se modifica a sí mismo funciona
internal class Decodificador(private val cpu: Machine) {
    private var seg = 0
    private var inicio = 0
    private var pos = 0
    private var forzado: RegisterName? = null
    private var rep = RepeatPrefix.NONE

    private class ModRm(val campo: Int, val rm: Operand)

    fun leer(segmento: Int, offset: Int): Instruction? {
        seg = segmento
        inicio = offset
        pos = offset
        forzado = null
        rep = RepeatPrefix.NONE

        var b = byte()
        var vueltas = 0
        while (esPrefijo(b) && vueltas++ < MAX_PREFIJOS) b = byte()

        return bloqueBajo(b) ?: bloqueMedio(b) ?: bloqueAlto(b)
    }

    private fun esPrefijo(b: Int): Boolean {
        val s = Codigos.PREFIJOS.indexOf(b)
        when {
            s >= 0 -> forzado = SEGMENTOS[s]
            b == 0xF3 -> rep = RepeatPrefix.WHILE_EQUAL
            b == 0xF2 -> rep = RepeatPrefix.WHILE_NOT_EQUAL
            b != 0xF0 -> return false
        }
        return true
    }

    // 00h..7Fh
    private fun bloqueBajo(b: Int): Instruction? {
        val w = if (b and 1 == 1) 16 else 8
        val r = b and 7
        return when {
            b < 0x40 && r < 6 -> alu(b, w)
            b and 0xE7 == 0x06 -> hacer(Op.PUSH, 16, reg(SEGMENTOS[b shr 3]))
            b == 0x07 || b == 0x17 || b == 0x1F -> hacer(Op.POP, 16, reg(SEGMENTOS[b shr 3]))
            b in 0x40..0x47 -> hacer(Op.INC, 16, reg(R16[r]))
            b in 0x48..0x4F -> hacer(Op.DEC, 16, reg(R16[r]))
            b in 0x50..0x57 -> hacer(Op.PUSH, 16, reg(R16[r]))
            b in 0x58..0x5F -> hacer(Op.POP, 16, reg(R16[r]))
            b in 0x70..0x7F -> salto(Op.JCC, rel8(), Condition.entries[b and 15])
            else -> suelto(b)
        }
    }

    private fun alu(b: Int, w: Int): Instruction {
        val op = Codigos.ALU[b shr 3]
        val forma = b and 7
        if (forma >= 4) return hacer(op, w, acumulador(w), imm(w))

        val m = modrm(w)
        val r = reg(porAncho(w)[m.campo])
        return if (forma < 2) hacer(op, w, m.rm, r) else hacer(op, w, r, m.rm)
    }

    // 80h..BFh
    private fun bloqueMedio(b: Int): Instruction? {
        if (b !in 0x80..0xBF) return null
        val w = if (b and 1 == 1) 16 else 8
        return when (b) {
            in 0x80..0x83 -> aluInmediata(b, w)
            0x84, 0x85 -> conModRm(Op.TEST, w, regPrimero = false)
            0x86, 0x87 -> conModRm(Op.XCHG, w, regPrimero = false)
            0x88, 0x89 -> conModRm(Op.MOV, w, regPrimero = false)
            0x8A, 0x8B -> conModRm(Op.MOV, w, regPrimero = true)
            0x8C -> modrm(16).let { hacer(Op.MOV, 16, it.rm, reg(SEGMENTOS[it.campo and 3])) }
            0x8D -> conModRm(Op.LEA, 16, regPrimero = true)
            0x8E -> modrm(16).let { hacer(Op.MOV, 16, reg(SEGMENTOS[it.campo and 3]), it.rm) }
            0x8F -> hacer(Op.POP, 16, modrm(16).rm)
            in 0x91..0x97 -> hacer(Op.XCHG, 16, reg(RegisterName.AX), reg(R16[b and 7]))
            0x9A -> lejano(Op.CALL)
            0xA0, 0xA1 -> hacer(Op.MOV, w, acumulador(w), directo(w))
            0xA2, 0xA3 -> directo(w).let { hacer(Op.MOV, w, it, acumulador(w)) }
            0xA8, 0xA9 -> hacer(Op.TEST, w, acumulador(w), imm(w))
            in 0xB0..0xB7 -> hacer(Op.MOV, 8, reg(R8[b and 7]), imm(8))
            in 0xB8..0xBF -> hacer(Op.MOV, 16, reg(R16[b and 7]), imm(16))
            else -> suelto(b)
        }
    }

    // C0h..FFh
    private fun bloqueAlto(b: Int): Instruction? {
        val w = if (b and 1 == 1) 16 else 8
        return when (b) {
            0xC2 -> hacer(Op.RET, 0, imm(16))
            0xC3 -> hacer(Op.RET, 0)
            0xC4 -> conModRm(Op.LES, 16, regPrimero = true)
            0xC5 -> conModRm(Op.LDS, 16, regPrimero = true)
            0xC6, 0xC7 -> modrm(w).let { hacer(Op.MOV, w, it.rm, imm(w)) }
            0xCA -> hacer(Op.RETF, 0, imm(16))
            0xCB -> hacer(Op.RETF, 0)
            0xCC -> hacer(Op.INT, 0, Operand.Immediate(3))
            0xCD -> hacer(Op.INT, 0, imm(8))
            in 0xD0..0xD3 -> giro(b, w)
            0xD4 -> { byte(); hacer(Op.AAM, 0) }
            0xD5 -> { byte(); hacer(Op.AAD, 0) }
            in 0xD8..0xDF -> modrm(16).let { hacer(Op.ESC, 0, Operand.Immediate(0), it.rm) }
            in 0xE0..0xE3 -> salto(Codigos.BUCLES[b - 0xE0], rel8())
            0xE4, 0xE5 -> hacer(Op.IN, w, acumulador(w), imm(8))
            0xE6, 0xE7 -> imm(8).let { hacer(Op.OUT, w, it, acumulador(w)) }
            0xE8 -> salto(Op.CALL, rel16())
            0xE9 -> salto(Op.JMP, rel16())
            0xEA -> lejano(Op.JMP)
            0xEB -> salto(Op.JMP, rel8())
            0xEC, 0xED -> hacer(Op.IN, w, acumulador(w), reg(RegisterName.DX))
            0xEE, 0xEF -> hacer(Op.OUT, w, reg(RegisterName.DX), acumulador(w))
            0xF6, 0xF7 -> grupoF6(w)
            0xFE, 0xFF -> grupoFF(w)
            else -> suelto(b)
        }
    }

    private fun aluInmediata(b: Int, w: Int): Instruction {
        val m = modrm(w)
        // 83h: byte con signo sobre operando de 16
        val dato = if (b == 0x83) Operand.Immediate(byte().toByte().toInt() and 0xFFFF) else imm(w)
        return hacer(Codigos.ALU[m.campo], w, m.rm, dato)
    }

    private fun giro(b: Int, w: Int): Instruction? {
        val m = modrm(w)
        val op = Codigos.GIROS[m.campo] ?: return null
        val veces = if (b >= 0xD2) reg(RegisterName.CL) else Operand.Immediate(1)
        return hacer(op, w, m.rm, veces)
    }

    private fun grupoF6(w: Int): Instruction? {
        val m = modrm(w)
        val op = Codigos.GRUPO_F6[m.campo] ?: return null
        return if (op == Op.TEST) hacer(op, w, m.rm, imm(w)) else hacer(op, w, m.rm)
    }

    private fun grupoFF(w: Int): Instruction? {
        val m = modrm(w)
        if (m.campo == 0) return hacer(Op.INC, w, m.rm)
        if (m.campo == 1) return hacer(Op.DEC, w, m.rm)
        if (w == 8) return null

        val mem = m.rm as? Operand.Memory
        val ancho32 = mem?.let { Operand.Memory(it.base, it.offset, it.segment, 32, it.index) }
        return when (m.campo) {
            2 -> hacer(Op.CALL, 16, m.rm)
            3 -> ancho32?.let { hacer(Op.CALL, 16, it) }
            4 -> hacer(Op.JMP, 16, m.rm)
            5 -> ancho32?.let { hacer(Op.JMP, 16, it) }
            6 -> hacer(Op.PUSH, 16, m.rm)
            else -> null
        }
    }

    private fun suelto(b: Int): Instruction? {
        val simple = Codigos.SUELTOS.entries.firstOrNull { it.value == b }
        if (simple != null) return hacer(simple.key, 0)

        val cadena = Codigos.CADENAS.entries.firstOrNull { it.value == (b and 0xFE) } ?: return null
        return hacer(cadena.key, if (b and 1 == 1) 16 else 8)
    }

    private fun conModRm(op: Op, w: Int, regPrimero: Boolean): Instruction {
        val m = modrm(w)
        val r = reg(porAncho(w)[m.campo])
        return if (regPrimero) hacer(op, w, r, m.rm) else hacer(op, w, m.rm, r)
    }

    private fun modrm(w: Int): ModRm {
        val b = byte()
        val mod = b shr 6
        val campo = (b shr 3) and 7
        val r = b and 7
        if (mod == 3) return ModRm(campo, reg(porAncho(w)[r]))
        if (mod == 0 && r == 6) return ModRm(campo, directo(w))

        val (base, indice) = Codigos.BASES[r]
        val desplazamiento = when (mod) {
            1 -> byte().toByte().toInt() and 0xFFFF
            2 -> word()
            else -> 0
        }
        val normal = if (base == RegisterName.BP) RegisterName.SS else RegisterName.DS
        return ModRm(campo, Operand.Memory(base, desplazamiento, forzado ?: normal, w, indice))
    }

    private fun directo(w: Int) = Operand.Memory(null, word(), forzado ?: RegisterName.DS, w)

    private fun lejano(op: Op): Instruction {
        val off = word()
        return hacer(op, 16, Operand.FarPointer(word(), off))
    }

    private fun salto(op: Op, rel: Int, condicion: Condition? = null): Instruction {
        val destino = Operand.Immediate((pos + rel) and 0xFFFF)
        return armar(op, 0, listOf(destino), condicion)
    }

    private fun hacer(op: Op, w: Int, vararg ops: Operand) = armar(op, w, ops.toList(), null)

    private fun armar(op: Op, w: Int, ops: List<Operand>, condicion: Condition?) = Instruction(
        0, inicio, op, condicion, ops, w, rep, (pos - inicio) and 0xFFFF
    )

    private fun byte(): Int = cpu.readByte(seg, pos).also { pos = (pos + 1) and 0xFFFF }

    private fun word(): Int {
        val bajo = byte()
        return bajo or (byte() shl 8)
    }

    // se lee antes de calcular el destino para que pos ya apunte a la siguiente
    private fun rel8(): Int = byte().toByte().toInt()

    private fun rel16(): Int = word().toShort().toInt()

    private fun imm(w: Int) = Operand.Immediate(if (w == 8) byte() else word())

    private fun reg(r: RegisterName) = Operand.Register(r)

    private fun acumulador(w: Int) = reg(if (w == 8) RegisterName.AL else RegisterName.AX)

    private fun porAncho(w: Int) = if (w == 8) R8 else R16

    private companion object {
        const val MAX_PREFIJOS = 4

        val R16 = RegisterName.entries.filter { it.group == RegisterGroup.GENERAL16 }.sortedBy { it.code }
        val R8 = RegisterName.entries.filter { it.group == RegisterGroup.GENERAL8 }.sortedBy { it.code }
        val SEGMENTOS = RegisterName.entries.filter { it.group == RegisterGroup.SEGMENT }.sortedBy { it.code }
    }
}
