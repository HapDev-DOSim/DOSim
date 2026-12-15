package com.keylerperales07.projectmountains.resimdos.runtime.asm

/**
 * Qué hace el bucle de ejecución después de una instrucción.
 *
 * [NEEDS_KEY] y [IDLE] suspenden el programa para que la consola pueda
 * recibir teclas, pero se diferencian en dónde se sigue al reanudar:
 * con NEEDS_KEY la instrucción no pudo completarse y se REPITE entera;
 * con IDLE ya se completó (era una consulta como "¿hay tecla?") y se
 * sigue con la siguiente.
 */
internal enum class Flow { CONTINUE, TERMINATE, NEEDS_KEY, IDLE }

/**
 * Ejecuta una [Instruction] sobre la [Machine]. Aquí vive lo que cada
 * instrucción HACE (mover datos, sumar, desplazar, decidir un salto) y
 * cómo deja las banderas; el estado en sí está en Machine y las
 * interrupciones en [InterruptHandler].
 *
 * Los operandos llegan ya validados por la [OpcodeTable] (combinación
 * permitida, ancho conocido, inmediato dentro de rango), así que aquí
 * no se vuelven a comprobar.
 */
internal class InstructionExecutor(
    private val machine: Machine,
    private val interrupts: InterruptHandler
) {

    /**
     * Vueltas de REP ejecutadas desde la última consulta. Un solo REP MOVSB con
     * CX = 65535 hace 65535 copias dentro de UNA instrucción; el bucle de
     * [AsmProgram] las suma a su cuenta de pasos para que el tope contra
     * programas colgados siga midiendo trabajo real y no instrucciones.
     */
    private var extraWork = 0L

    fun takeExtraWork(): Long {
        val work = extraWork
        extraWork = 0
        return work
    }

    fun execute(instruction: Instruction): Flow {
        val operands = instruction.operands
        val width = instruction.width

        // Por defecto se sigue con la casilla siguiente; los saltos lo sobrescriben abajo.
        machine.ip = instruction.nextAddress

        when (instruction.op) {
            Op.NOP -> Unit

            Op.MOV -> write(operands[0], width, read(operands[1], width))
            Op.XCHG -> {
                val first = read(operands[0], width)
                val second = read(operands[1], width)
                write(operands[0], width, second)
                write(operands[1], width, first)
            }
            Op.LEA -> write(operands[0], 16, effectiveOffset(operands[1] as Operand.Memory))
            Op.LDS, Op.LES -> loadPointer(instruction)
            Op.XLAT -> machine.writeRegister(
                RegisterName.AL,
                machine.readByte(
                    machine.readRegister(RegisterName.DS),
                    machine.readRegister(RegisterName.BX) + machine.readRegister(RegisterName.AL)
                )
            )
            Op.LAHF -> machine.writeRegister(RegisterName.AH, (machine.flags and LAHF_FLAGS) or 0x02)
            Op.SAHF -> machine.flags = (machine.flags and LAHF_FLAGS.inv()) or (machine.readRegister(RegisterName.AH) and LAHF_FLAGS)
            // No hay hardware detrás de los puertos: IN lee lo que lee un bus sin dispositivo (todo unos) y OUT se descarta.
            Op.IN -> write(operands[0], width, if (width == 8) 0xFF else 0xFFFF)
            Op.OUT -> Unit

            Op.CLC -> machine.setFlag(Machine.CF, false)
            Op.STC -> machine.setFlag(Machine.CF, true)
            Op.CMC -> machine.setFlag(Machine.CF, !machine.flag(Machine.CF))
            Op.CLI -> machine.setFlag(Machine.IF, false)
            Op.STI -> machine.setFlag(Machine.IF, true)

            Op.ADD -> write(operands[0], width, add(read(operands[0], width), read(operands[1], width), width))
            Op.ADC -> write(operands[0], width, add(read(operands[0], width), read(operands[1], width), width, carryIn()))
            Op.SUB -> write(operands[0], width, subtract(read(operands[0], width), read(operands[1], width), width))
            Op.SBB -> write(operands[0], width, subtract(read(operands[0], width), read(operands[1], width), width, carryIn()))
            Op.CMP -> subtract(read(operands[0], width), read(operands[1], width), width)
            Op.INC -> step(operands[0], width, increase = true)
            Op.DEC -> step(operands[0], width, increase = false)
            // NEG es 0 - operando: deja las mismas banderas que esa resta (CF = 1 salvo que el operando fuera 0).
            Op.NEG -> write(operands[0], width, subtract(0, read(operands[0], width), width))

            Op.MUL, Op.IMUL -> multiply(instruction)
            // Un divisor cero o un cociente que no cabe lo atiende INT 0, igual que en el 8086.
            Op.DIV, Op.IDIV -> if (!divide(instruction)) return interrupt(0, instruction)
            Op.CBW -> machine.writeRegister(RegisterName.AX, signed8(machine.readRegister(RegisterName.AL)))
            Op.CWD -> machine.writeRegister(
                RegisterName.DX,
                if ((machine.readRegister(RegisterName.AX) and 0x8000) != 0) 0xFFFF else 0
            )
            Op.AAA, Op.AAS, Op.AAM, Op.AAD, Op.DAA, Op.DAS -> bcdAdjust(instruction.op)

            Op.AND, Op.OR, Op.XOR ->
                write(operands[0], width, logic(instruction.op, read(operands[0], width), read(operands[1], width), width))
            Op.TEST -> logic(Op.TEST, read(operands[0], width), read(operands[1], width), width)
            // NOT es la única instrucción lógica que no toca ninguna bandera.
            Op.NOT -> write(operands[0], width, read(operands[0], width).inv() and maskOf(width))

            Op.SHL, Op.SHR, Op.SAR, Op.ROL, Op.ROR, Op.RCL, Op.RCR -> shiftOrRotate(instruction)

            Op.MOVS, Op.CMPS, Op.SCAS, Op.LODS, Op.STOS -> runString(instruction)
            Op.CLD -> machine.setFlag(Machine.DF, false)
            Op.STD -> machine.setFlag(Machine.DF, true)

            Op.PUSH -> pushOperand(operands[0])
            Op.POP -> write(operands[0], 16, pop())
            Op.PUSHF -> push((machine.flags and Machine.FLAG_MASK) or FLAGS_ALWAYS_SET)
            Op.POPF -> machine.flags = pop() and Machine.FLAG_MASK

            Op.JMP -> {
                val far = farTargetOf(operands[0])
                if (far == null) {
                    machine.ip = branchTarget(operands[0])
                } else {
                    machine.writeRegister(RegisterName.CS, far.first)
                    machine.ip = far.second
                }
            }
            Op.LOOP, Op.LOOPE, Op.LOOPNE -> {
                val remaining = (machine.readRegister(RegisterName.CX) - 1) and 0xFFFF
                machine.writeRegister(RegisterName.CX, remaining)
                val zero = machine.flag(Machine.ZF)
                val taken = remaining != 0 && when (instruction.op) {
                    Op.LOOPE -> zero
                    Op.LOOPNE -> !zero
                    else -> true
                }
                if (taken) machine.ip = branchTarget(operands[0])
            }
            Op.JCXZ -> if (machine.readRegister(RegisterName.CX) == 0) machine.ip = branchTarget(operands[0])
            Op.JCC -> {
                val condition = checkNotNull(instruction.condition) { "JCC sin condición" }
                if (conditionHolds(condition)) machine.ip = branchTarget(operands[0])
            }
            Op.CALL -> {
                // El destino se lee antes de apilar: un CALL indirecto podría depender de la pila.
                val far = farTargetOf(operands[0])
                val nearTarget = if (far == null) branchTarget(operands[0]) else 0
                // Una llamada lejana guarda también CS: primero el segmento y luego el desplazamiento.
                if (far != null) push(machine.readRegister(RegisterName.CS))
                push(instruction.nextAddress)
                if (far == null) {
                    machine.ip = nearTarget
                } else {
                    machine.writeRegister(RegisterName.CS, far.first)
                    machine.ip = far.second
                }
            }
            Op.RET, Op.RETF -> {
                machine.ip = pop()
                if (instruction.op == Op.RETF) machine.writeRegister(RegisterName.CS, pop())
                // RET n descarta además n bytes de parámetros que el llamador dejó apilados.
                val discard = (operands.firstOrNull() as Operand.Immediate?)?.value ?: 0
                machine.writeRegister(RegisterName.SP, machine.readRegister(RegisterName.SP) + discard)
            }

            Op.INT -> return interrupt((operands[0] as Operand.Immediate).value, instruction)
            Op.INTO -> if (machine.flag(Machine.OF)) return interrupt(4, instruction)
            Op.IRET -> {
                machine.ip = pop()
                machine.writeRegister(RegisterName.CS, pop())
                machine.flags = pop() and Machine.FLAG_MASK
            }

            // Sin interrupciones de hardware nadie despertaría a un HLT: se trata como el fin del programa.
            Op.HLT -> return Flow.TERMINATE
            // No hay coprocesador 8087 (fuera de alcance): WAIT y ESC no tienen nada que esperar ni ejecutar.
            Op.WAIT, Op.ESC -> Unit
        }
        return Flow.CONTINUE
    }

    // ---------------------------------------------------------------- interrupciones

    /**
     * Lanza la interrupción [number] como el 8086: mira su vector en la tabla de
     * 0000:0000. Si apunta al segmento "de ROM" ([Machine.HOST_SEGMENT]) la atiende el
     * simulador y el desplazamiento del vector dice qué servicio es. Si apunta a otro
     * lado es código del programa (instalado con INT 21h función 25h): se apilan las
     * banderas, CS y la dirección de retorno, se apagan IF y TF, y se salta a él; su
     * IRET devuelve el control a la instrucción siguiente. Un vector en 0000:0000 es
     * una interrupción que nadie instaló.
     */
    private fun interrupt(number: Int, instruction: Instruction): Flow {
        val offset = machine.readWord(0, number * 4)
        val segment = machine.readWord(0, number * 4 + 2)

        if (segment == 0 && offset == 0) return service(number, instruction)
        if (segment == Machine.HOST_SEGMENT) return service(offset, instruction)

        push((machine.flags and Machine.FLAG_MASK) or FLAGS_ALWAYS_SET)
        push(machine.readRegister(RegisterName.CS))
        push(instruction.nextAddress)
        machine.setFlag(Machine.IF, false)
        machine.setFlag(Machine.TF, false)
        machine.writeRegister(RegisterName.CS, segment)
        machine.ip = offset
        return Flow.CONTINUE
    }

    /**
     * Un programa que engancha una interrupción y después salta al vector original
     * (JMP DWORD PTR [original], o PUSHF + CALL DWORD PTR [original]) cae en el
     * segmento "de ROM" con el desplazamiento del servicio. Como allí no hay código,
     * el bucle de ejecución llama a esta función: atiende el servicio y vuelve al
     * llamador como lo haría su IRET, pero conservando las banderas que dejó el
     * servicio (CF con un error, por ejemplo) y recuperando solo IF y TF.
     */
    fun runService(line: Int): Flow {
        val flow = interrupts.handle(machine.ip, line)
        // Si falta la tecla no se retorna: al reanudar se vuelve a entrar con el mismo IP.
        if (flow == Flow.CONTINUE || flow == Flow.IDLE) {
            machine.ip = pop()
            machine.writeRegister(RegisterName.CS, pop())
            val saved = pop()
            val kept = Machine.IF or Machine.TF
            machine.flags = (machine.flags and kept.inv()) or (saved and kept)
        }
        return flow
    }

    private fun service(number: Int, instruction: Instruction): Flow {
        val flow = interrupts.handle(number, instruction.line)
        // Sin tecla no hay resultado que guardar: al reanudar se vuelve a ejecutar este mismo INT.
        if (flow == Flow.NEEDS_KEY) machine.ip = instruction.address
        return flow
    }

    /**
     * Segmento y desplazamiento de un salto lejano, o null si el salto es cercano. Viene
     * escrito en el programa (JMP FAR etiqueta) o guardado en memoria como doble palabra
     * (JMP DWORD PTR [vector]): primero el desplazamiento y después el segmento.
     */
    private fun farTargetOf(operand: Operand): Pair<Int, Int>? = when (operand) {
        is Operand.FarPointer -> operand.segment to operand.offset
        is Operand.Memory ->
            if (operand.width == 32) {
                val segment = machine.readRegister(operand.segment)
                val offset = effectiveOffset(operand)
                machine.readWord(segment, offset + 2) to machine.readWord(segment, offset)
            } else {
                null
            }
        else -> null
    }

    /** Destino de un salto o llamada: la etiqueta, o la dirección que guarda el registro o la palabra de memoria. */
    private fun branchTarget(operand: Operand): Int =
        if (operand is Operand.Immediate) operand.value and 0xFFFF else read(operand, 16) and 0xFFFF

    // ---------------------------------------------------------------- acceso a operandos

    private fun read(operand: Operand, width: Int): Int = when (operand) {
        is Operand.Register -> machine.readRegister(operand.register)
        is Operand.Immediate -> operand.value and maskOf(width)
        is Operand.FarPointer -> throw IllegalStateException("Dirección lejana como dato: el parser debió rechazarla")
        is Operand.Memory -> {
            val segment = machine.readRegister(operand.segment)
            val offset = effectiveOffset(operand)
            if (width == 8) machine.readByte(segment, offset) else machine.readWord(segment, offset)
        }
    }

    private fun write(operand: Operand, width: Int, value: Int) {
        when (operand) {
            is Operand.Register -> machine.writeRegister(operand.register, value)
            is Operand.Memory -> {
                val segment = machine.readRegister(operand.segment)
                val offset = effectiveOffset(operand)
                if (width == 8) machine.writeByte(segment, offset, value) else machine.writeWord(segment, offset, value)
            }
            is Operand.Immediate -> throw IllegalStateException("Destino inmediato: el parser debió rechazarlo")
            is Operand.FarPointer -> throw IllegalStateException("Dirección lejana como destino: el parser debió rechazarla")
        }
    }

    private fun effectiveOffset(operand: Operand.Memory): Int {
        val base = operand.base
        return if (base != null) machine.readRegister(base) else operand.offset
    }

    // ---------------------------------------------------------------- pila

    /**
     * PUSH baja SP y DESPUÉS lee el operando. El orden importa solo en
     * PUSH SP: el 8086 apila el valor ya decrementado (los procesadores
     * posteriores apilan el original), y los programas de la época que
     * dependían de eso siguen funcionando igual aquí.
     */
    private fun pushOperand(operand: Operand) {
        val sp = (machine.readRegister(RegisterName.SP) - 2) and 0xFFFF
        machine.writeRegister(RegisterName.SP, sp)
        machine.writeWord(machine.readRegister(RegisterName.SS), sp, read(operand, 16))
    }

    private fun push(value: Int) {
        val sp = (machine.readRegister(RegisterName.SP) - 2) and 0xFFFF
        machine.writeRegister(RegisterName.SP, sp)
        machine.writeWord(machine.readRegister(RegisterName.SS), sp, value)
    }

    private fun pop(): Int {
        val sp = machine.readRegister(RegisterName.SP)
        val value = machine.readWord(machine.readRegister(RegisterName.SS), sp)
        machine.writeRegister(RegisterName.SP, (sp + 2) and 0xFFFF)
        return value
    }

    // ---------------------------------------------------------------- aritmética y banderas

    private fun maskOf(width: Int): Int = if (width == 8) 0xFF else 0xFFFF

    private fun signBitOf(width: Int): Int = if (width == 8) 0x80 else 0x8000

    private fun carryIn(): Int = if (machine.flag(Machine.CF)) 1 else 0

    private fun signed8(value: Int): Int = (value shl 24) shr 24

    private fun signed16(value: Int): Int = (value shl 16) shr 16

    /** ADD, y ADC cuando [carryIn] es 1: el acarreo de la operación anterior se suma como un bit más. */
    private fun add(a: Int, b: Int, width: Int, carryIn: Int = 0): Int {
        val full = a + b + carryIn
        val result = full and maskOf(width)
        machine.setFlag(Machine.CF, full > maskOf(width))
        machine.setFlag(Machine.AF, ((a xor b xor result) and 0x10) != 0)
        // Desbordamiento con signo: los dos sumandos tienen el mismo signo y el resultado el contrario.
        machine.setFlag(Machine.OF, ((a xor result) and (b xor result) and signBitOf(width)) != 0)
        setResultFlags(result, width)
        return result
    }

    /** SUB, CMP y NEG; con [carryIn] = 1 es SBB, que además resta el "préstamo" de la operación anterior. */
    private fun subtract(a: Int, b: Int, width: Int, carryIn: Int = 0): Int {
        val full = a - b - carryIn
        val result = full and maskOf(width)
        // En una resta CF es el "préstamo": ocurre cuando lo que se resta (con el préstamo) supera al minuendo sin signo.
        machine.setFlag(Machine.CF, full < 0)
        machine.setFlag(Machine.AF, ((a xor b xor result) and 0x10) != 0)
        // Desbordamiento con signo: los operandos tienen signo distinto y el resultado cambia el del minuendo.
        machine.setFlag(Machine.OF, ((a xor b) and (a xor result) and signBitOf(width)) != 0)
        setResultFlags(result, width)
        return result
    }

    /** ZF, SF y PF dependen solo del resultado; PF mira únicamente el byte bajo, aunque la operación sea de 16 bits. */
    private fun setResultFlags(result: Int, width: Int) {
        machine.setFlag(Machine.ZF, result == 0)
        machine.setFlag(Machine.SF, (result and signBitOf(width)) != 0)
        machine.setFlag(Machine.PF, Integer.bitCount(result and 0xFF) % 2 == 0)
    }

    /** INC y DEC actualizan todas las banderas menos CF, que conservan tal como estaba. */
    private fun step(operand: Operand, width: Int, increase: Boolean) {
        val carryBefore = machine.flag(Machine.CF)
        val current = read(operand, width)
        val result = if (increase) add(current, 1, width) else subtract(current, 1, width)
        machine.setFlag(Machine.CF, carryBefore)
        write(operand, width, result)
    }

    /**
     * AND, OR, XOR y TEST (que es un AND que no guarda el resultado).
     * Las cuatro apagan CF y OF; AF queda indefinido en el 8086 y aquí se apaga.
     */
    private fun logic(op: Op, a: Int, b: Int, width: Int): Int {
        val result = when (op) {
            Op.AND, Op.TEST -> a and b
            Op.OR -> a or b
            else -> a xor b
        }
        machine.setFlag(Machine.CF, false)
        machine.setFlag(Machine.OF, false)
        machine.setFlag(Machine.AF, false)
        setResultFlags(result, width)
        return result
    }

    // ---------------------------------------------------------------- multiplicación y división

    /**
     * MUL e IMUL con un operando: el otro factor es AL (resultado en AX) o AX
     * (resultado en DX:AX). CF y OF indican que el resultado necesita la mitad
     * alta: en MUL, que no es cero; en IMUL, que no es la simple extensión de
     * signo de la mitad baja. SF, ZF, PF y AF quedan indefinidos en el 8086 y
     * aquí no se tocan.
     */
    private fun multiply(instruction: Instruction) {
        val width = instruction.width
        val source = read(instruction.operands[0], width)
        val signed = instruction.op == Op.IMUL

        val overflow: Boolean
        if (width == 8) {
            val al = machine.readRegister(RegisterName.AL)
            val product = if (signed) signed8(al) * signed8(source) else al * source
            machine.writeRegister(RegisterName.AX, product)
            overflow = if (signed) product !in -128..127 else (product and 0xFF00) != 0
        } else {
            val ax = machine.readRegister(RegisterName.AX)
            val product: Long = if (signed) signed16(ax).toLong() * signed16(source) else ax.toLong() * source
            machine.writeRegister(RegisterName.AX, (product and 0xFFFF).toInt())
            machine.writeRegister(RegisterName.DX, ((product shr 16) and 0xFFFF).toInt())
            overflow = if (signed) product !in -32768L..32767L else ((product shr 16) and 0xFFFF) != 0L
        }
        machine.setFlag(Machine.CF, overflow)
        machine.setFlag(Machine.OF, overflow)
    }

    /**
     * DIV e IDIV: el dividendo es AX (divisor de 8 bits; cociente en AL y resto
     * en AH) o DX:AX (divisor de 16; cociente en AX y resto en DX). Devuelve
     * falso si hay que lanzar INT 0: divisor cero o cociente que no cabe. En
     * IDIV el cociente es truncado hacia cero y el resto lleva el signo del
     * dividendo; el 8086 rechaza además el cociente más negativo (-128 o
     * -32768), que los procesadores posteriores sí aceptan.
     */
    private fun divide(instruction: Instruction): Boolean {
        val width = instruction.width
        val divisor = read(instruction.operands[0], width)
        if (divisor == 0) return false
        val signed = instruction.op == Op.IDIV

        if (width == 8) {
            val dividend = machine.readRegister(RegisterName.AX)
            val quotient: Int
            val remainder: Int
            if (signed) {
                val signedDividend = signed16(dividend)
                val signedDivisor = signed8(divisor)
                quotient = signedDividend / signedDivisor
                remainder = signedDividend % signedDivisor
                if (quotient > 127 || quotient < -127) return false
            } else {
                quotient = dividend / divisor
                remainder = dividend % divisor
                if (quotient > 0xFF) return false
            }
            machine.writeRegister(RegisterName.AL, quotient and 0xFF)
            machine.writeRegister(RegisterName.AH, remainder and 0xFF)
        } else {
            val high = machine.readRegister(RegisterName.DX)
            val low = machine.readRegister(RegisterName.AX)
            if (signed) {
                val dividend = (high shl 16) or low
                val signedDivisor = signed16(divisor)
                val quotient = dividend / signedDivisor
                val remainder = dividend % signedDivisor
                if (quotient > 32767 || quotient < -32767) return false
                machine.writeRegister(RegisterName.AX, quotient and 0xFFFF)
                machine.writeRegister(RegisterName.DX, remainder and 0xFFFF)
            } else {
                val dividend = (high.toLong() shl 16) or low.toLong()
                val quotient = dividend / divisor
                if (quotient > 0xFFFF) return false
                machine.writeRegister(RegisterName.AX, quotient.toInt())
                machine.writeRegister(RegisterName.DX, (dividend % divisor).toInt())
            }
        }
        return true
    }

    // ---------------------------------------------------------------- BCD

    /**
     * Ajustes decimales de AL. AAA y AAS dejan un dígito BCD desempaquetado
     * (0 a 9) en AL y corrigen AH; DAA y DAS corrigen una suma o resta de dos
     * números BCD empaquetados (dos dígitos por byte). AAM separa AL en dos
     * dígitos (AH = AL / 10, AL = AL % 10) y AAD hace lo contrario
     * (AL = AH * 10 + AL, AH = 0). OF queda indefinido en el 8086.
     */
    private fun bcdAdjust(op: Op) {
        val al = machine.readRegister(RegisterName.AL)
        val ah = machine.readRegister(RegisterName.AH)

        when (op) {
            Op.AAA, Op.AAS -> {
                val adjust = (al and 0x0F) > 9 || machine.flag(Machine.AF)
                if (adjust) {
                    val direction = if (op == Op.AAA) 1 else -1
                    machine.writeRegister(RegisterName.AL, (al + 6 * direction) and 0x0F)
                    machine.writeRegister(RegisterName.AH, ah + direction)
                } else {
                    machine.writeRegister(RegisterName.AL, al and 0x0F)
                }
                machine.setFlag(Machine.AF, adjust)
                machine.setFlag(Machine.CF, adjust)
            }
            Op.AAM -> {
                machine.writeRegister(RegisterName.AH, al / 10)
                machine.writeRegister(RegisterName.AL, al % 10)
                setResultFlags(al % 10, 8)
            }
            Op.AAD -> {
                val value = (ah * 10 + al) and 0xFF
                machine.writeRegister(RegisterName.AL, value)
                machine.writeRegister(RegisterName.AH, 0)
                setResultFlags(value, 8)
            }
            Op.DAA, Op.DAS -> decimalAdjust(op == Op.DAA, al)
            else -> throw IllegalStateException("No es un ajuste BCD: $op")
        }
    }

    /**
     * DAA/DAS. Primero corrige el dígito bajo si pasó de 9 o hubo acarreo
     * auxiliar (suma o resta 6), y después el alto si el byte original pasaba
     * de 99h o había acarreo (suma o resta 60h). El acarreo final es el del
     * ajuste del dígito alto, o el del bajo si ese se desbordó.
     */
    private fun decimalAdjust(addition: Boolean, original: Int) {
        val carryBefore = machine.flag(Machine.CF)
        val lowAdjust = (original and 0x0F) > 9 || machine.flag(Machine.AF)

        var value = original
        var carry = false
        if (lowAdjust) {
            val moved = if (addition) value + 6 else value - 6
            carry = carryBefore || (if (addition) moved > 0xFF else original < 6)
            value = moved and 0xFF
        }
        if (original > 0x99 || carryBefore) {
            value = (if (addition) value + 0x60 else value - 0x60) and 0xFF
            carry = true
        } else {
            carry = false
        }

        machine.writeRegister(RegisterName.AL, value)
        machine.setFlag(Machine.AF, lowAdjust)
        machine.setFlag(Machine.CF, carry)
        setResultFlags(value, 8)
    }

    /** LDS y LES: la dirección guarda un puntero lejano (primero el desplazamiento y luego el segmento). */
    private fun loadPointer(instruction: Instruction) {
        val source = instruction.operands[1] as Operand.Memory
        val segment = machine.readRegister(source.segment)
        val offset = effectiveOffset(source)
        // Se leen las dos palabras antes de escribir: el destino puede ser el registro base de la dirección.
        val pointerOffset = machine.readWord(segment, offset)
        val pointerSegment = machine.readWord(segment, offset + 2)
        write(instruction.operands[0], 16, pointerOffset)
        machine.writeRegister(if (instruction.op == Op.LDS) RegisterName.DS else RegisterName.ES, pointerSegment)
    }

    // ---------------------------------------------------------------- cadenas

    /**
     * Sin prefijo hace una sola vuelta. Con prefijo repite mientras CX no
     * sea cero, descontando 1 de CX por vuelta; CMPS y SCAS además se
     * detienen en cuanto ZF contradice al prefijo (REPE sigue mientras
     * sean iguales, REPNE mientras sean distintos). Con CX = 0 al empezar
     * no se hace ni una vuelta, y las banderas quedan como estaban.
     */
    private fun runString(instruction: Instruction) {
        val op = instruction.op
        val width = instruction.width
        val repeat = instruction.repeat

        if (repeat == RepeatPrefix.NONE) {
            stringStep(op, width)
            return
        }

        val comparing = op == Op.CMPS || op == Op.SCAS
        while (machine.readRegister(RegisterName.CX) != 0) {
            stringStep(op, width)
            extraWork++
            moveIndex(RegisterName.CX, -1)

            if (comparing) {
                val equal = machine.flag(Machine.ZF)
                if (repeat == RepeatPrefix.WHILE_EQUAL && !equal) break
                if (repeat == RepeatPrefix.WHILE_NOT_EQUAL && equal) break
            }
        }
    }

    /**
     * Una vuelta de la instrucción de cadena. El origen es siempre DS:SI y el
     * destino siempre ES:DI (el 8086 no permite cambiar el destino). DF decide
     * si los índices suben (CLD) o bajan (STD) al terminar la vuelta.
     */
    private fun stringStep(op: Op, width: Int) {
        val unit = if (width == 8) 1 else 2
        val delta = if (machine.flag(Machine.DF)) -unit else unit
        val dataSegment = machine.readRegister(RegisterName.DS)
        val extraSegment = machine.readRegister(RegisterName.ES)
        val source = machine.readRegister(RegisterName.SI)
        val destination = machine.readRegister(RegisterName.DI)
        val accumulator = if (width == 8) RegisterName.AL else RegisterName.AX

        when (op) {
            Op.MOVS -> {
                storeMemory(extraSegment, destination, width, loadMemory(dataSegment, source, width))
                moveIndex(RegisterName.SI, delta)
                moveIndex(RegisterName.DI, delta)
            }
            Op.CMPS -> {
                // Compara origen - destino, igual que CMP [SI], [DI] si existiera esa forma.
                subtract(loadMemory(dataSegment, source, width), loadMemory(extraSegment, destination, width), width)
                moveIndex(RegisterName.SI, delta)
                moveIndex(RegisterName.DI, delta)
            }
            Op.SCAS -> {
                subtract(machine.readRegister(accumulator), loadMemory(extraSegment, destination, width), width)
                moveIndex(RegisterName.DI, delta)
            }
            Op.LODS -> {
                machine.writeRegister(accumulator, loadMemory(dataSegment, source, width))
                moveIndex(RegisterName.SI, delta)
            }
            Op.STOS -> {
                storeMemory(extraSegment, destination, width, machine.readRegister(accumulator))
                moveIndex(RegisterName.DI, delta)
            }
            else -> throw IllegalStateException("No es una instrucción de cadena: $op")
        }
    }

    private fun loadMemory(segment: Int, offset: Int, width: Int): Int =
        if (width == 8) machine.readByte(segment, offset) else machine.readWord(segment, offset)

    private fun storeMemory(segment: Int, offset: Int, width: Int, value: Int) {
        if (width == 8) machine.writeByte(segment, offset, value) else machine.writeWord(segment, offset, value)
    }

    /** Suma [delta] (puede ser negativo) a un registro de 16 bits; writeRegister recorta a 16 bits, así que SI = 0 con delta -1 da FFFFh. */
    private fun moveIndex(register: RegisterName, delta: Int) {
        machine.writeRegister(register, machine.readRegister(register) + delta)
    }

    // ---------------------------------------------------------------- desplazamientos y rotaciones

    /**
     * El contador es 1 o CL, y se respeta tal cual (el 8086 no lo recorta
     * a 5 bits como los procesadores posteriores): SHL AX, CL con
     * CL = 20 desplaza veinte veces y deja AX en cero. Con contador 0 no
     * pasa nada, ni siquiera cambian las banderas. Se aplica de a un bit
     * por vuelta, que es exactamente cómo el microcódigo lo hace.
     */
    private fun shiftOrRotate(instruction: Instruction) {
        val target = instruction.operands[0]
        val width = instruction.width
        val countOperand = instruction.operands[1]
        val count = if (countOperand is Operand.Register) machine.readRegister(RegisterName.CL) else 1
        if (count == 0) return

        var value = read(target, width)
        repeat(count) { value = shiftOnce(instruction.op, value, width) }
        write(target, width, value)
    }

    private fun shiftOnce(op: Op, value: Int, width: Int): Int {
        val mask = maskOf(width)
        val sign = signBitOf(width)
        val carryIn = if (machine.flag(Machine.CF)) 1 else 0

        val result: Int
        val carryOut: Boolean
        val overflow: Boolean

        when (op) {
            Op.SHL -> {
                carryOut = (value and sign) != 0
                result = (value shl 1) and mask
                overflow = ((result and sign) != 0) != carryOut
            }
            Op.SHR -> {
                carryOut = (value and 1) != 0
                result = value ushr 1
                overflow = (value and sign) != 0
            }
            Op.SAR -> {
                // El bit de signo se copia hacia la derecha: el número conserva su signo.
                carryOut = (value and 1) != 0
                result = (value ushr 1) or (value and sign)
                overflow = false
            }
            Op.ROL -> {
                carryOut = (value and sign) != 0
                result = ((value shl 1) and mask) or (if (carryOut) 1 else 0)
                overflow = ((result and sign) != 0) != carryOut
            }
            Op.ROR -> {
                carryOut = (value and 1) != 0
                result = (value ushr 1) or (if (carryOut) sign else 0)
                // OF = los dos bits más altos del resultado difieren.
                overflow = ((result and sign) != 0) != ((result and (sign shr 1)) != 0)
            }
            Op.RCL -> {
                // La rotación "con acarreo" trata a CF como un bit más del número.
                carryOut = (value and sign) != 0
                result = ((value shl 1) and mask) or carryIn
                overflow = ((result and sign) != 0) != carryOut
            }
            Op.RCR -> {
                carryOut = (value and 1) != 0
                result = (value ushr 1) or (carryIn * sign)
                overflow = ((value and sign) != 0) != (carryIn == 1)
            }
            else -> throw IllegalStateException("Operación sin desplazamiento: $op")
        }

        machine.setFlag(Machine.CF, carryOut)
        machine.setFlag(Machine.OF, overflow)
        // Los desplazamientos reflejan el resultado en ZF, SF y PF; las rotaciones no las tocan.
        if (op == Op.SHL || op == Op.SHR || op == Op.SAR) setResultFlags(result, width)
        return result
    }

    private fun conditionHolds(condition: Condition): Boolean {
        val carry = machine.flag(Machine.CF)
        val zero = machine.flag(Machine.ZF)
        val sign = machine.flag(Machine.SF)
        val overflow = machine.flag(Machine.OF)
        val parity = machine.flag(Machine.PF)

        return when (condition) {
            Condition.O -> overflow
            Condition.NO -> !overflow
            Condition.B -> carry
            Condition.AE -> !carry
            Condition.E -> zero
            Condition.NE -> !zero
            Condition.BE -> carry || zero
            Condition.A -> !carry && !zero
            Condition.S -> sign
            Condition.NS -> !sign
            Condition.P -> parity
            Condition.NP -> !parity
            Condition.L -> sign != overflow
            Condition.GE -> sign == overflow
            Condition.LE -> zero || sign != overflow
            Condition.G -> !zero && sign == overflow
        }
    }

    private companion object {
        /** En la palabra de banderas que PUSHF apila, el 8086 deja siempre en 1 el bit 1 y los bits 12 a 15. */
        const val FLAGS_ALWAYS_SET = 0xF002

        /** Las cinco banderas que LAHF copia a AH y SAHF restaura: SF, ZF, AF, PF y CF. */
        const val LAHF_FLAGS = 0x00D5
    }
}
