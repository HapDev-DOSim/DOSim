package com.keylerperales07.projectmountains.resimdos.runtime.asm

import com.keylerperales07.projectmountains.resimdos.runtime.ProcessContext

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

        // DOS deja un espacio delante de los argumentos
        val joined = context.args.joinToString(" ")
        val tail = (if (joined.isEmpty()) "" else " " + joined).take(MAX_TAIL)
        machine.writeByte(PSP_SEGMENT, 0x80, tail.length)
        for ((index, ch) in tail.withIndex()) machine.writeByte(PSP_SEGMENT, 0x81 + index, ch.code and 0xFF)
        machine.writeByte(PSP_SEGMENT, 0x81 + tail.length, 0x0D)

        val (_, consumed) = files.parseFilename(PSP_SEGMENT, 0x81, PSP_SEGMENT, 0x5C, 0x01)
        files.parseFilename(PSP_SEGMENT, 0x81 + consumed, PSP_SEGMENT, 0x6C, 0x01)
    }

    private fun startCom(image: ProgramImage) {
        for (register in listOf(RegisterName.CS, RegisterName.DS, RegisterName.ES, RegisterName.SS)) {
            machine.writeRegister(register, image.entrySegment)
        }
        machine.ip = image.entryOffset
        machine.writeRegister(RegisterName.SP, image.stackPointer)
        machine.writeWord(image.stackSegment, image.stackPointer, 0)
    }

    private fun startExe(image: ProgramImage) {
        machine.writeRegister(RegisterName.DS, PSP_SEGMENT)
        machine.writeRegister(RegisterName.ES, PSP_SEGMENT)
        machine.writeRegister(RegisterName.CS, image.entrySegment)
        machine.ip = image.entryOffset
        machine.writeRegister(RegisterName.SS, image.stackSegment)
        machine.writeRegister(RegisterName.SP, image.stackPointer)
    }

    companion object {
        const val PSP_SEGMENT = 0x0100

        const val PSP_PARAGRAPHS = 0x10

        const val MEMORY_TOP_SEGMENT = 0xA000

        private const val MAX_TAIL = 126

        private val HOST_INTERRUPTS = listOf(0x00, 0x01, 0x03, 0x04, 0x10, 0x16, 0x20, 0x21, 0x25, 0x26, 0x27)
    }
}