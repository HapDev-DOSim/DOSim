package com.keylerperales07.projectmountains.resimdos.runtime.asm

import java.io.ByteArrayOutputStream

internal class Codigo(val bytes: ByteArray, val reubicar: List<Int>)

// una instancia por instrucción
internal class Codificador(private val ins: Instruction, private val estricto: Boolean) {
    private val out = ByteArrayOutputStream()
    private val reubicar = ArrayList<Int>()
    private val w = if (ins.width == 16) 1 else 0
    private val ops = ins.operands

    fun emitir(): Codigo {
        if (ins.repeat == RepeatPrefix.WHILE_EQUAL) db(0xF3)
        if (ins.repeat == RepeatPrefix.WHILE_NOT_EQUAL) db(0xF2)
        prefijoSegmento()
        cuerpo()
        return Codigo(out.toByteArray(), reubicar)
    }

    private fun prefijoSegmento() {
        val mem = ops.filterIsInstance<Operand.Memory>().firstOrNull() ?: return
        val normal = if (mem.base == RegisterName.BP) RegisterName.SS else RegisterName.DS
        if (mem.segment != normal) db(Codigos.PREFIJOS[mem.segment.code])
    }

    private fun cuerpo() {
        val suelto = Codigos.SUELTOS[ins.op]
        if (suelto != null) return db(suelto)

        val cadena = Codigos.CADENAS[ins.op]
        if (cadena != null) return db(cadena + w)

        if (ins.op in Codigos.ALU) return aritmetica(Codigos.ALU.indexOf(ins.op))
        if (ins.op in Codigos.GIROS) return giro(Codigos.GIROS.indexOf(ins.op))
        if (ins.op in Codigos.BUCLES) return corto(0xE0 + Codigos.BUCLES.indexOf(ins.op))

        when (ins.op) {
            Op.MOV -> mover()
            Op.TEST -> probar()
            Op.XCHG -> intercambiar()
            Op.LEA -> cargar(0x8D)
            Op.LES -> cargar(0xC4)
            Op.LDS -> cargar(0xC5)
            Op.INC -> unario(0xFE, 0)
            Op.DEC -> unario(0xFE, 1)
            Op.NOT, Op.NEG, Op.MUL, Op.IMUL, Op.DIV, Op.IDIV -> unario(0xF6, Codigos.GRUPO_F6.indexOf(ins.op))
            Op.PUSH -> apilar()
            Op.POP -> desapilar()
            Op.JCC -> corto(0x70 + checkNotNull(ins.condition).ordinal)
            Op.JMP -> saltar(0xE9, 0xEA, 4)
            Op.CALL -> saltar(0xE8, 0x9A, 2)
            Op.RET -> retorno(0xC2)
            Op.RETF -> retorno(0xCA)
            Op.INT -> { db(0xCD); db(valor(0)) }
            Op.AAM -> { db(0xD4); db(10) }
            Op.AAD -> { db(0xD5); db(10) }
            Op.IN -> puerto(0xE4, ops[1])
            Op.OUT -> puerto(0xE6, ops[0])
            Op.ESC -> { db(0xD8 + (valor(0) shr 3)); modrm(valor(0) and 7, ops[1]) }
            else -> throw AsmException("Invalid operand", ins.line)
        }
    }

    private fun aritmetica(n: Int) {
        val dst = ops[0]
        val src = ops[1]
        when {
            src is Operand.Immediate -> { db(0x80 + w); modrm(n, dst); inmediato(src) }
            src is Operand.Register -> { db(n * 8 + w); modrm(src.register.code, dst) }
            else -> { db(n * 8 + 2 + w); modrm(reg(dst), src) }
        }
    }

    private fun mover() {
        val dst = ops[0]
        val src = ops[1]
        when {
            esSegmento(dst) -> { db(0x8E); modrm(reg(dst), src) }
            esSegmento(src) -> { db(0x8C); modrm(reg(src), dst) }
            src is Operand.Immediate && dst is Operand.Register -> {
                db(0xB0 + w * 8 + dst.register.code)
                inmediato(src)
            }
            src is Operand.Immediate -> { db(0xC6 + w); modrm(0, dst); inmediato(src) }
            src is Operand.Register -> { db(0x88 + w); modrm(src.register.code, dst) }
            else -> { db(0x8A + w); modrm(reg(dst), src) }
        }
    }

    private fun probar() {
        val src = ops[1]
        if (src is Operand.Immediate) {
            db(0xF6 + w)
            modrm(0, ops[0])
            inmediato(src)
            return
        }
        db(0x84 + w)
        if (src is Operand.Register) modrm(src.register.code, ops[0]) else modrm(reg(ops[0]), src)
    }

    private fun intercambiar() {
        val primero = ops[0]
        val segundo = ops[1]
        db(0x86 + w)
        if (segundo is Operand.Register) modrm(segundo.register.code, primero) else modrm(reg(primero), segundo)
    }

    private fun cargar(codigo: Int) {
        db(codigo)
        modrm(reg(ops[0]), ops[1])
    }

    private fun unario(codigo: Int, ext: Int) {
        db(codigo + w)
        modrm(ext, ops[0])
    }

    private fun giro(ext: Int) {
        val porCl = if (ops[1] is Operand.Register) 2 else 0
        db(0xD0 + porCl + w)
        modrm(ext, ops[0])
    }

    private fun apilar() {
        val t = ops[0]
        when {
            esSegmento(t) -> db(0x06 + reg(t) * 8)
            t is Operand.Register -> db(0x50 + t.register.code)
            else -> { db(0xFF); modrm(6, t) }
        }
    }

    private fun desapilar() {
        val t = ops[0]
        when {
            esSegmento(t) -> db(0x07 + reg(t) * 8)
            t is Operand.Register -> db(0x58 + t.register.code)
            else -> { db(0x8F); modrm(0, t) }
        }
    }

    private fun corto(codigo: Int) {
        val rel = valor(0) - (ins.address + out.size() + 2)
        if (estricto && rel !in -128..127) throw AsmException("Jump out of range", ins.line)
        db(codigo)
        db(rel)
    }

    private fun saltar(cerca: Int, lejos: Int, ext: Int) {
        val t = ops[0]
        when {
            t is Operand.Immediate -> {
                val rel = t.value - (ins.address + out.size() + 3)
                db(cerca)
                dw(rel)
            }
            t is Operand.FarPointer -> {
                db(lejos)
                dw(t.offset)
                reubicar.add(out.size())
                dw(t.segment)
            }
            else -> {
                val largo = if (t is Operand.Memory && t.width == 32) 1 else 0
                db(0xFF)
                modrm(ext + largo, t)
            }
        }
    }

    private fun retorno(codigo: Int) {
        if (ops.isEmpty()) return db(codigo + 1)
        db(codigo)
        dw(valor(0))
    }

    private fun puerto(codigo: Int, cual: Operand) {
        if (cual is Operand.Immediate) {
            db(codigo + w)
            db(cual.value)
        } else {
            db(codigo + 8 + w)
        }
    }

    private fun modrm(campo: Int, rm: Operand) {
        if (rm is Operand.Register) return db(0xC0 or (campo shl 3) or rm.register.code)

        val mem = rm as Operand.Memory
        if (mem.base == null) {
            db((campo shl 3) or 6)
            dw(mem.offset)
            return
        }
        db((campo shl 3) or Codigos.BASES.indexOf(mem.base to mem.index))
    }

    private fun inmediato(src: Operand.Immediate) {
        if (src.esSegmento) reubicar.add(out.size())
        if (w == 1) dw(src.value) else db(src.value)
    }

    private fun esSegmento(o: Operand) = o is Operand.Register && o.register.group == RegisterGroup.SEGMENT

    private fun reg(o: Operand): Int = (o as Operand.Register).register.code

    private fun valor(i: Int): Int = (ops[i] as Operand.Immediate).value

    private fun db(v: Int) = out.write(v and 0xFF)

    private fun dw(v: Int) {
        db(v)
        db(v shr 8)
    }
}
