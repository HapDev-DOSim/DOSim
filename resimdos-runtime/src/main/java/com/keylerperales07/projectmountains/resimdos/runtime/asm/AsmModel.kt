package com.keylerperales07.projectmountains.resimdos.runtime.asm

// sin codificación a bytes todavía: cada instrucción ocupa una casilla fija
internal const val INSTRUCTION_SLOT_BYTES = 3

internal class AsmException(val reason: String, val line: Int? = null, val source: String? = null) : Exception(reason) {
    fun render(): String = when {
        line == null || line == 0 -> reason
        source == null -> reason + " in line " + line
        else -> reason + " in line " + line + " of " + source
    }
}

internal sealed class Expr {
    class Literal(val value: Int) : Expr()
    class Symbol(val name: String) : Expr()
    object Here : Expr()
    class Negate(val inner: Expr) : Expr()
    class Binary(val operator: Char, val left: Expr, val right: Expr) : Expr()
}

internal sealed class RawOperand {
    class Register(val register: RegisterName) : RawOperand()
    class Immediate(val expr: Expr) : RawOperand()

    class Far(val expr: Expr) : RawOperand()

    class Memory(
        val base: RegisterName?,
        val address: Expr?,
        val width: Int?,
        val segment: RegisterName?
    ) : RawOperand()
}

internal sealed class Operand {
    class Register(val register: RegisterName) : Operand()
    class Immediate(val value: Int, val esSegmento: Boolean = false) : Operand()

    class FarPointer(val segment: Int, val offset: Int) : Operand()

    class Memory(
        val base: RegisterName?,
        val offset: Int,
        val segment: RegisterName,
        val width: Int?,
        val index: RegisterName? = null
    ) : Operand()
}

internal enum class Op {
    MOV, ADD, ADC, SUB, SBB, CMP, INC, DEC, NEG,
    MUL, IMUL, DIV, IDIV, CBW, CWD,
    AAA, AAS, AAM, AAD, DAA, DAS,
    AND, OR, XOR, NOT, TEST,
    SHL, SHR, SAR, ROL, ROR, RCL, RCR,
    LEA, LDS, LES, XCHG, XLAT, LAHF, SAHF, IN, OUT,
    PUSH, POP, PUSHF, POPF,
    MOVS, CMPS, SCAS, LODS, STOS,
    CLC, STC, CMC, CLD, STD, CLI, STI,
    JMP, JCC, LOOP, LOOPE, LOOPNE, JCXZ, CALL, RET, RETF,
    INT, INTO, IRET,
    NOP, HLT, WAIT, ESC
}

internal enum class RepeatPrefix { NONE, WHILE_EQUAL, WHILE_NOT_EQUAL }

internal enum class Condition { O, NO, B, AE, E, NE, BE, A, S, NS, P, NP, L, GE, LE, G }

internal class Instruction(
    val line: Int,
    val address: Int,
    val op: Op,
    val condition: Condition?,
    val operands: List<Operand>,
    val width: Int,
    val repeat: RepeatPrefix = RepeatPrefix.NONE,
    val length: Int = INSTRUCTION_SLOT_BYTES,
    val orden: Int = 0
) {
    val nextAddress: Int get() = (address + length) and 0xFFFF
}

internal class DataBlock(val offset: Int, val bytes: ByteArray, val reubicar: List<Int> = emptyList())

internal class ImageSegment(
    val name: String,
    val base: Int,
    val size: Int,
    val isStack: Boolean,
    val dataBlocks: List<DataBlock>,
    val instructions: Map<Int, Instruction>
) {
    fun instructionAt(offset: Int): Instruction? = instructions[offset]
}

internal class ProgramImage(
    val isExe: Boolean,
    val segments: List<ImageSegment>,
    val entrySegment: Int,
    val entryOffset: Int,
    val stackSegment: Int,
    val stackPointer: Int
) {
    private val byBase: Map<Int, ImageSegment> = segments.sortedBy { it.size }.associateBy { it.base }

    fun instructionAt(segment: Int, offset: Int): Instruction? = byBase[segment]?.instructionAt(offset)
}
