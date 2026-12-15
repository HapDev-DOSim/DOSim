package com.keylerperales07.projectmountains.resimdos.runtime.asm

/**
 * Cuánto ocupa cada instrucción en el contador de posiciones.
 *
 * Mientras el motor ejecute el texto directamente no existe la
 * codificación a bytes, así que el tamaño real de cada instrucción no
 * se conoce. Todas ocupan una "casilla" fija; lo único que importa es
 * que el código y los datos no se pisen y que las etiquetas tengan
 * direcciones coherentes. Se reemplaza por el tamaño exacto de cada
 * una cuando la [OpcodeTable] reciba la columna de bytes, junto con el
 * ensamblador a bytes. Una consecuencia que ya se nota con la pila: la
 * dirección de retorno que CALL deja guardada es la de la casilla
 * siguiente, no un desplazamiento de bytes reales.
 */
internal const val INSTRUCTION_SLOT_BYTES = 3

/**
 * Error del lenguaje ASM, al leer el texto o al ejecutarlo. [line] es
 * el número de línea del archivo (la línea 1 es FILETYPE=ASM). Solo es
 * null cuando el fallo no pertenece a una línea concreta, como cuando
 * la ejecución cae sobre bytes de datos. [source] es el nombre del archivo
 * cuando el error está en uno traído con INCLUDE; si es null, el error
 * es del archivo principal. Dentro de una macro la línea citada es la de
 * la llamada, no la del cuerpo. Los textos van en inglés y breves, al
 * estilo MS-DOS.
 */
internal class AsmException(val reason: String, val line: Int? = null, val source: String? = null) : Exception(reason) {
    fun render(): String = when {
        line == null -> reason
        source == null -> "$reason in line $line"
        else -> "$reason in line $line of $source"
    }
}

/** Expresión de un operando, ya leída pero todavía sin valor: los símbolos se resuelven en la segunda pasada. */
internal sealed class Expr {
    class Literal(val value: Int) : Expr()
    class Symbol(val name: String) : Expr()
    object Here : Expr()
    class Negate(val inner: Expr) : Expr()
    class Binary(val operator: Char, val left: Expr, val right: Expr) : Expr()
}

/** Operando tal como sale de la primera pasada: las expresiones aún no tienen valor. */
internal sealed class RawOperand {
    class Register(val register: RegisterName) : RawOperand()
    class Immediate(val expr: Expr) : RawOperand()

    /** Destino lejano escrito con FAR (JMP FAR etiqueta): se resuelve a segmento y desplazamiento. */
    class Far(val expr: Expr) : RawOperand()

    /** [base] es BX, SI o DI en el modo indirecto; [address] es la dirección del modo directo. [width] solo viene si el texto dijo BYTE PTR o WORD PTR. */
    class Memory(
        val base: RegisterName?,
        val address: Expr?,
        val width: Int?,
        val segment: RegisterName?
    ) : RawOperand()
}

/** Operando ya resuelto, listo para ejecutarse sin volver a evaluar nada. */
internal sealed class Operand {
    class Register(val register: RegisterName) : Operand()
    class Immediate(val value: Int) : Operand()

    /** Dirección lejana ya resuelta: [segment] es el párrafo donde el cargador puso el segmento de la etiqueta. */
    class FarPointer(val segment: Int, val offset: Int) : Operand()

    /** Con [base] el desplazamiento sale del registro; sin él se usa [offset]. [segment] ya trae DS si el programa no puso prefijo. */
    class Memory(
        val base: RegisterName?,
        val offset: Int,
        val segment: RegisterName,
        val width: Int?
    ) : Operand()
}

/**
 * Las operaciones que sabe ejecutar la máquina. Varios mnemónicos pueden
 * llevar a la misma (SAL es SHL) y los 16 saltos condicionales comparten
 * JCC, distinguidos por su [Condition]; la correspondencia está en la
 * [OpcodeTable].
 */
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

/**
 * Prefijo de repetición de una instrucción de cadena. REP y REPE/REPZ son
 * el mismo prefijo (F3h en el 8086) y REPNE/REPNZ el otro (F2h), así que
 * aquí solo hay dos, más "sin prefijo". Solo CMPS y SCAS miran ZF para
 * decidir si siguen; con MOVS, LODS y STOS cualquier prefijo repite CX
 * veces sin condición.
 */
internal enum class RepeatPrefix { NONE, WHILE_EQUAL, WHILE_NOT_EQUAL }

/** Condiciones de los saltos; los alias (JZ = JE, JNAE = JB...) se resuelven en el parser. */
internal enum class Condition { O, NO, B, AE, E, NE, BE, A, S, NS, P, NP, L, GE, LE, G }

/**
 * Una instrucción lista para ejecutar. [width] es 8 o 16 según los
 * operandos (0 en NOP, INT y saltos, que no operan sobre datos).
 * [address] es el desplazamiento dentro del segmento del programa.
 */
internal class Instruction(
    val line: Int,
    val address: Int,
    val op: Op,
    val condition: Condition?,
    val operands: List<Operand>,
    val width: Int,
    val repeat: RepeatPrefix = RepeatPrefix.NONE
) {
    val nextAddress: Int get() = (address + INSTRUCTION_SLOT_BYTES) and 0xFFFF
}

internal class DataBlock(val offset: Int, val bytes: ByteArray)

/**
 * Un segmento ya colocado en memoria: [base] es su dirección de segmento (en
 * párrafos de 16 bytes) y [size] cuánto mide. Las instrucciones NO viven en la
 * memoria de la máquina (no hay bytes que poner ahí todavía), así que cada
 * segmento las guarda por desplazamiento; los datos (DB/DW/DD) sí se copian.
 * Un .COM tiene un solo segmento, el mismo del PSP.
 */
internal class ImageSegment(
    val name: String,
    val base: Int,
    val size: Int,
    val isStack: Boolean,
    val dataBlocks: List<DataBlock>,
    private val instructions: Map<Int, Instruction>
) {
    fun instructionAt(offset: Int): Instruction? = instructions[offset]
}

/**
 * Resultado de leer un archivo .ASM: los segmentos con su código y sus datos, el
 * punto de entrada (CS:IP) y dónde arranca la pila (SS:SP). Para un .COM la
 * pila es la del propio segmento (SP = FFFEh); para un .EXE, la del segmento
 * declarado con STACK.
 */
internal class ProgramImage(
    val isExe: Boolean,
    val segments: List<ImageSegment>,
    val entrySegment: Int,
    val entryOffset: Int,
    val stackSegment: Int,
    val stackPointer: Int
) {
    /** Los segmentos de tamaño cero comparten dirección con el siguiente: gana el más grande, que es el que tiene el código. */
    private val byBase: Map<Int, ImageSegment> = segments.sortedBy { it.size }.associateBy { it.base }

    fun instructionAt(segment: Int, offset: Int): Instruction? = byBase[segment]?.instructionAt(offset)
}
