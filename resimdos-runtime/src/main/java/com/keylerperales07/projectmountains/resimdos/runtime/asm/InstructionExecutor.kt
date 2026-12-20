package com.keylerperales07.projectmountains.resimdos.runtime.asm

internal enum class Flow { CONTINUE, TERMINATE, NEEDS_KEY, IDLE }

internal class InstructionExecutor(
    private val machine: Machine,
    private val interrupts: InterruptHandler
) {
    private var extraWork = 0L

    fun takeExtraWork(): Long {
        val work = extraWork
        extraWork = 0
        return work
    }

    fun execute(instruction: Instruction): Flow {
        val operands = instruction.operands
        val width = instruction.width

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

            // bus sin dispositivo: todo unos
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

            Op.NEG -> write(operands[0], width, subtract(0, read(operands[0], width), width))

            Op.MUL, Op.IMUL -> multiply(instruction)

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
                val far = farTargetOf(operands[0])
                val nearTarget = if (far == null) branchTarget(operands[0]) else 0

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

            // nada lo despertaría: fin del programa
            Op.HLT -> return Flow.TERMINATE

            Op.WAIT, Op.ESC -> Unit
        }
        return Flow.CONTINUE
    }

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

    // retorna como un IRET pero deja las banderas del servicio (salvo IF y TF)
    fun runService(line: Int): Flow {
        val flow = interrupts.handle(machine.ip, line)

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

        if (flow == Flow.NEEDS_KEY) machine.ip = instruction.address
        return flow
    }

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

    private fun branchTarget(operand: Operand): Int =
        if (operand is Operand.Immediate) operand.value and 0xFFFF else read(operand, 16) and 0xFFFF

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

    // PUSH SP apila el valor ya decrementado, como el 8086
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

    private fun maskOf(width: Int): Int = if (width == 8) 0xFF else 0xFFFF

    private fun signBitOf(width: Int): Int = if (width == 8) 0x80 else 0x8000

    private fun carryIn(): Int = if (machine.flag(Machine.CF)) 1 else 0

    private fun signed8(value: Int): Int = (value shl 24) shr 24

    private fun signed16(value: Int): Int = (value shl 16) shr 16

    private fun add(a: Int, b: Int, width: Int, carryIn: Int = 0): Int {
        val full = a + b + carryIn
        val result = full and maskOf(width)
        machine.setFlag(Machine.CF, full > maskOf(width))
        machine.setFlag(Machine.AF, ((a xor b xor result) and 0x10) != 0)

        machine.setFlag(Machine.OF, ((a xor result) and (b xor result) and signBitOf(width)) != 0)
        setResultFlags(result, width)
        return result
    }

    private fun subtract(a: Int, b: Int, width: Int, carryIn: Int = 0): Int {
        val full = a - b - carryIn
        val result = full and maskOf(width)

        machine.setFlag(Machine.CF, full < 0)
        machine.setFlag(Machine.AF, ((a xor b xor result) and 0x10) != 0)

        machine.setFlag(Machine.OF, ((a xor b) and (a xor result) and signBitOf(width)) != 0)
        setResultFlags(result, width)
        return result
    }

    private fun setResultFlags(result: Int, width: Int) {
        machine.setFlag(Machine.ZF, result == 0)
        machine.setFlag(Machine.SF, (result and signBitOf(width)) != 0)
        machine.setFlag(Machine.PF, Integer.bitCount(result and 0xFF) % 2 == 0)
    }

    private fun step(operand: Operand, width: Int, increase: Boolean) {
        val carryBefore = machine.flag(Machine.CF)
        val current = read(operand, width)
        val result = if (increase) add(current, 1, width) else subtract(current, 1, width)
        machine.setFlag(Machine.CF, carryBefore)
        write(operand, width, result)
    }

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

    // el 8086 rechaza también -128 y -32768 como cociente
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
            else -> throw IllegalStateException("No es un ajuste BCD: " + op)
        }
    }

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

    private fun loadPointer(instruction: Instruction) {
        val source = instruction.operands[1] as Operand.Memory
        val segment = machine.readRegister(source.segment)
        val offset = effectiveOffset(source)

        val pointerOffset = machine.readWord(segment, offset)
        val pointerSegment = machine.readWord(segment, offset + 2)
        write(instruction.operands[0], 16, pointerOffset)
        machine.writeRegister(if (instruction.op == Op.LDS) RegisterName.DS else RegisterName.ES, pointerSegment)
    }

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
            else -> throw IllegalStateException("No es una instrucción de cadena: " + op)
        }
    }

    private fun loadMemory(segment: Int, offset: Int, width: Int): Int =
        if (width == 8) machine.readByte(segment, offset) else machine.readWord(segment, offset)

    private fun storeMemory(segment: Int, offset: Int, width: Int, value: Int) {
        if (width == 8) machine.writeByte(segment, offset, value) else machine.writeWord(segment, offset, value)
    }

    private fun moveIndex(register: RegisterName, delta: Int) {
        machine.writeRegister(register, machine.readRegister(register) + delta)
    }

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

                overflow = ((result and sign) != 0) != ((result and (sign shr 1)) != 0)
            }
            Op.RCL -> {
                carryOut = (value and sign) != 0
                result = ((value shl 1) and mask) or carryIn
                overflow = ((result and sign) != 0) != carryOut
            }
            Op.RCR -> {
                carryOut = (value and 1) != 0
                result = (value ushr 1) or (carryIn * sign)
                overflow = ((value and sign) != 0) != (carryIn == 1)
            }
            else -> throw IllegalStateException("Operación sin desplazamiento: " + op)
        }

        machine.setFlag(Machine.CF, carryOut)
        machine.setFlag(Machine.OF, overflow)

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
        const val FLAGS_ALWAYS_SET = 0xF002

        const val LAHF_FLAGS = 0x00D5
    }
}