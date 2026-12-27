package com.keylerperales07.projectmountains.resimdos.runtime.asm

import com.keylerperales07.projectmountains.resimdos.runtime.Cp437
import com.keylerperales07.projectmountains.resimdos.runtime.KeyboardBuffer
import com.keylerperales07.projectmountains.resimdos.runtime.ProcessContext
import com.keylerperales07.projectmountains.resimdos.runtime.shell.DosClock
import com.keylerperales07.projectmountains.resimdos.runtime.shell.DosClockFormat
import java.util.Locale

internal class ConsoleOutput(private val context: ProcessContext, private val video: VideoMemory) {
    private val pending = StringBuilder()
    private var lineOpen = false

    fun write(code: Int) {
        if (video.inUse()) {
            video.teletype(code)
            return
        }
        when (code) {
            0x0A -> endLine()
            0x0D -> Unit
            0x00 -> Unit
            else -> pending.append(Cp437.glyph(code))
        }
    }

    fun finish() {
        if (pending.isNotEmpty()) endLine()
    }

    fun suspendForInput() {
        context.offerPrompt(pending.toString())
        pending.setLength(0)
        lineOpen = true
    }

    private fun endLine() {
        if (lineOpen) {
            lineOpen = false

            if (pending.isEmpty()) return
        }
        context.writeLine(pending.toString())
        pending.setLength(0)
    }
}

internal class InterruptHandler(
    private val machine: Machine,
    private val console: ConsoleOutput,
    private val keyboard: KeyboardBuffer,
    private val files: FcbService,
    private val clock: DosClock,
    private val bios: BiosInterrupts
) {
    private var verifyWrites = false

    fun handle(number: Int, line: Int): Flow = when (number) {
        0x00 -> throw AsmException("Divide overflow", line)

        0x01, 0x03, 0x04 -> Flow.CONTINUE
        0x10 -> bios.screen(line)
        0x16 -> bios.keyboard(line)
        0x20 -> Flow.TERMINATE
        0x21 -> dosFunction(line)
        0x25, 0x26 -> absoluteDiskAccess()

        0x27 -> Flow.TERMINATE
        else -> throw AsmException("Unsupported interrupt " + hex(number), line)
    }

    private fun dosFunction(line: Int): Flow {
        val function = machine.readRegister(RegisterName.AH)
        return when (function) {
            0x00 -> Flow.TERMINATE
            0x01, 0x07, 0x08 -> readKey()
            0x03 -> {
                machine.writeRegister(RegisterName.AL, 0x1A)
                Flow.CONTINUE
            }

            0x04, 0x05 -> Flow.CONTINUE
            0x02 -> {
                console.write(machine.readRegister(RegisterName.DL))
                Flow.CONTINUE
            }
            0x06 -> directConsole()
            0x09 -> {
                printDollarString(line)
                Flow.CONTINUE
            }
            0x0A -> readBufferedLine()
            0x0B -> inputStatus()
            0x0C -> flushThenRead(line)

            0x0D -> {
                files.flushAll()
                Flow.CONTINUE
            }
            0x0E -> {
                machine.writeRegister(RegisterName.AL, 1)
                Flow.CONTINUE
            }
            0x0F -> withFcb(files::open)
            0x10 -> withFcb(files::close)
            0x11 -> withFcb(files::searchFirst)
            0x12 -> withFcb(files::searchNext)
            0x13 -> withFcb(files::delete)
            0x14 -> withFcb(files::readSequential)
            0x15 -> withFcb(files::writeSequential)
            0x16 -> withFcb(files::create)
            0x17 -> withFcb(files::rename)
            0x19 -> {
                machine.writeRegister(RegisterName.AL, files.currentDriveIndex())
                Flow.CONTINUE
            }
            0x1A -> {
                files.setDta(machine.readRegister(RegisterName.DS), machine.readRegister(RegisterName.DX))
                Flow.CONTINUE
            }
            0x1B -> {
                files.allocationInfo(0)
                Flow.CONTINUE
            }
            0x1C -> {
                files.allocationInfo(machine.readRegister(RegisterName.DL))
                Flow.CONTINUE
            }
            0x21 -> withFcb(files::randomRead)
            0x22 -> withFcb(files::randomWrite)
            0x23 -> withFcb(files::fileSizeInRecords)
            0x25 -> setVector()
            0x26 -> createPsp()
            0x24 -> {
                files.setRandomFromPosition(machine.readRegister(RegisterName.DS), machine.readRegister(RegisterName.DX))
                Flow.CONTINUE
            }
            0x27 -> blockTransfer(write = false)
            0x28 -> blockTransfer(write = true)
            0x29 -> parseFilename()

            0x2A -> getDate()
            0x2B -> setDate()
            0x2C -> getTime()
            0x2D -> setTime()
            0x2E -> {
                verifyWrites = machine.readRegister(RegisterName.AL) != 0
                Flow.CONTINUE
            }
            else -> throw AsmException("Unsupported DOS function " + hex(function), line)
        }
    }

    private fun withFcb(action: (segment: Int, offset: Int) -> Int): Flow {
        val code = action(machine.readRegister(RegisterName.DS), machine.readRegister(RegisterName.DX))
        machine.writeRegister(RegisterName.AL, code)
        return Flow.CONTINUE
    }

    private fun setVector(): Flow {
        val number = machine.readRegister(RegisterName.AL)
        machine.writeWord(0, number * 4, machine.readRegister(RegisterName.DX))
        machine.writeWord(0, number * 4 + 2, machine.readRegister(RegisterName.DS))
        return Flow.CONTINUE
    }

    private fun createPsp(): Flow {
        val target = machine.readRegister(RegisterName.DX)
        for (i in 0 until 256) machine.writeByte(target, i, machine.readByte(files.pspSegment, i))
        return Flow.CONTINUE
    }

    private fun blockTransfer(write: Boolean): Flow {
        val segment = machine.readRegister(RegisterName.DS)
        val offset = machine.readRegister(RegisterName.DX)
        val count = machine.readRegister(RegisterName.CX)

        val result = if (write) files.randomBlockWrite(segment, offset, count) else files.randomBlockRead(segment, offset, count)
        machine.writeRegister(RegisterName.CX, result.records)
        machine.writeRegister(RegisterName.AL, result.code)
        return Flow.CONTINUE
    }

    private fun parseFilename(): Flow {
        val textOffset = machine.readRegister(RegisterName.SI)
        val (code, consumed) = files.parseFilename(
            machine.readRegister(RegisterName.DS), textOffset,
            machine.readRegister(RegisterName.ES), machine.readRegister(RegisterName.DI),
            machine.readRegister(RegisterName.AL)
        )
        machine.writeRegister(RegisterName.SI, textOffset + consumed)
        machine.writeRegister(RegisterName.AL, code)
        return Flow.CONTINUE
    }

    // DOS deja las banderas viejas en la pila: el programa hace POPF
    private fun absoluteDiskAccess(): Flow {
        val sp = (machine.readRegister(RegisterName.SP) - 2) and 0xFFFF
        machine.writeRegister(RegisterName.SP, sp)
        machine.writeWord(
            machine.readRegister(RegisterName.SS), sp,
            (machine.flags and Machine.FLAG_MASK) or FLAGS_ALWAYS_SET
        )

        val unit = machine.readRegister(RegisterName.AL)
        machine.writeRegister(RegisterName.AX, if (unit == files.currentDriveIndex()) 0x0C else 0x01)
        machine.setFlag(Machine.CF, true)
        return Flow.CONTINUE
    }

    private fun getDate(): Flow {
        val date = clock.currentDate()
        machine.writeRegister(RegisterName.CX, date.year)
        machine.writeRegister(RegisterName.DH, date.month)
        machine.writeRegister(RegisterName.DL, date.day)
        machine.writeRegister(RegisterName.AL, clock.currentDayOfWeek())
        return Flow.CONTINUE
    }

    private fun setDate(): Flow {
        val date = DosClockFormat.parseDate(
            "%d-%d-%d".format(
                Locale.ROOT,
                machine.readRegister(RegisterName.DH),
                machine.readRegister(RegisterName.DL),
                machine.readRegister(RegisterName.CX)
            )
        )
        if (date == null) {
            machine.writeRegister(RegisterName.AL, 0xFF)
        } else {
            clock.setDate(date)
            machine.writeRegister(RegisterName.AL, 0)
        }
        return Flow.CONTINUE
    }

    private fun getTime(): Flow {
        val time = clock.currentTime()
        machine.writeRegister(RegisterName.CH, time.hour)
        machine.writeRegister(RegisterName.CL, time.minute)
        machine.writeRegister(RegisterName.DH, time.second)
        machine.writeRegister(RegisterName.DL, time.centis)
        return Flow.CONTINUE
    }

    private fun setTime(): Flow {
        val time = DosClockFormat.parseTime(
            "%d:%d:%d.%02d".format(
                Locale.ROOT,
                machine.readRegister(RegisterName.CH),
                machine.readRegister(RegisterName.CL),
                machine.readRegister(RegisterName.DH),
                machine.readRegister(RegisterName.DL)
            )
        )
        if (time == null) {
            machine.writeRegister(RegisterName.AL, 0xFF)
        } else {
            clock.setTime(time)
            machine.writeRegister(RegisterName.AL, 0)
        }
        return Flow.CONTINUE
    }

    private fun readKey(): Flow {
        val key = keyboard.poll() ?: return Flow.NEEDS_KEY
        machine.writeRegister(RegisterName.AL, key)
        return Flow.CONTINUE
    }

    private fun directConsole(): Flow {
        val dl = machine.readRegister(RegisterName.DL)
        if (dl != 0xFF) {
            console.write(dl)
            return Flow.CONTINUE
        }

        val key = keyboard.poll()
        if (key == null) {
            machine.setFlag(Machine.ZF, true)
            machine.writeRegister(RegisterName.AL, 0)
            return Flow.IDLE
        }
        machine.setFlag(Machine.ZF, false)
        machine.writeRegister(RegisterName.AL, key)
        return Flow.CONTINUE
    }

    private fun inputStatus(): Flow {
        val available = !keyboard.isEmpty()
        machine.writeRegister(RegisterName.AL, if (available) 0xFF else 0x00)
        return if (available) Flow.CONTINUE else Flow.IDLE
    }

    private fun readBufferedLine(): Flow {
        val segment = machine.readRegister(RegisterName.DS)
        val base = machine.readRegister(RegisterName.DX)
        val capacity = machine.readByte(segment, base)
        if (capacity == 0) return Flow.CONTINUE
        if (!keyboard.hasCompleteLine()) return Flow.NEEDS_KEY

        var count = 0
        while (true) {
            val key = keyboard.poll() ?: break
            if (key == KeyboardBuffer.ENTER) break
            if (count < capacity - 1) {
                machine.writeByte(segment, base + 2 + count, key)
                count++
            }
        }
        machine.writeByte(segment, base + 1, count)
        machine.writeByte(segment, base + 2 + count, KeyboardBuffer.ENTER)
        return Flow.CONTINUE
    }

    // AH = AL: si espera y el INT se repite, ya no vuelve a vaciar el búfer
    private fun flushThenRead(line: Int): Flow {
        keyboard.clear()
        val requested = machine.readRegister(RegisterName.AL)
        if (requested !in KEYBOARD_FUNCTIONS) {
            machine.writeRegister(RegisterName.AL, 0)
            return Flow.CONTINUE
        }
        machine.writeRegister(RegisterName.AH, requested)
        return dosFunction(line)
    }

    private fun printDollarString(line: Int) {
        val segment = machine.readRegister(RegisterName.DS)
        var offset = machine.readRegister(RegisterName.DX)

        for (scanned in 0..0xFFFF) {
            val code = machine.readByte(segment, offset)
            if (code == '$'.code) return
            console.write(code)
            offset = (offset + 1) and 0xFFFF
        }
        throw AsmException("Missing \$ terminator", line)
    }

    private fun hex(value: Int): String = "%02X".format(value) + "h"

    private companion object {
        val KEYBOARD_FUNCTIONS = setOf(0x01, 0x06, 0x07, 0x08, 0x0A)

        const val FLAGS_ALWAYS_SET = 0xF002
    }
}
