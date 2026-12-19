package com.keylerperales07.projectmountains.resimdos.runtime.asm

internal enum class RegisterGroup { GENERAL16, GENERAL8, SEGMENT }

internal enum class RegisterName(val width: Int, val code: Int, val group: RegisterGroup) {
    AX(16, 0, RegisterGroup.GENERAL16),
    CX(16, 1, RegisterGroup.GENERAL16),
    DX(16, 2, RegisterGroup.GENERAL16),
    BX(16, 3, RegisterGroup.GENERAL16),
    SP(16, 4, RegisterGroup.GENERAL16),
    BP(16, 5, RegisterGroup.GENERAL16),
    SI(16, 6, RegisterGroup.GENERAL16),
    DI(16, 7, RegisterGroup.GENERAL16),

    AL(8, 0, RegisterGroup.GENERAL8),
    CL(8, 1, RegisterGroup.GENERAL8),
    DL(8, 2, RegisterGroup.GENERAL8),
    BL(8, 3, RegisterGroup.GENERAL8),
    AH(8, 4, RegisterGroup.GENERAL8),
    CH(8, 5, RegisterGroup.GENERAL8),
    DH(8, 6, RegisterGroup.GENERAL8),
    BH(8, 7, RegisterGroup.GENERAL8),

    ES(16, 0, RegisterGroup.SEGMENT),
    CS(16, 1, RegisterGroup.SEGMENT),
    SS(16, 2, RegisterGroup.SEGMENT),
    DS(16, 3, RegisterGroup.SEGMENT);

    companion object {
        private val byName = entries.associateBy { it.name }

        fun fromText(text: String): RegisterName? = byName[text.uppercase()]
    }
}

internal class Machine {
    companion object {
        const val MEMORY_SIZE = 0x100000

        // los vectores de los servicios del simulador apuntan a F000:número
        const val HOST_SEGMENT = 0xF000

        const val VIDEO_START = 0xB8000
        const val VIDEO_END = 0xBC000

        const val CF = 0x0001
        const val PF = 0x0004
        const val AF = 0x0010
        const val ZF = 0x0040
        const val SF = 0x0080
        const val TF = 0x0100
        const val IF = 0x0200
        const val DF = 0x0400
        const val OF = 0x0800

        const val FLAG_MASK = CF or PF or AF or ZF or SF or TF or IF or DF or OF
    }

    val memory = ByteArray(MEMORY_SIZE)

    private val general = IntArray(8)
    private val segments = IntArray(4)

    var ip: Int = 0
        set(value) { field = value and 0xFFFF }

    var flags: Int = 0

    var videoTouched = false

    fun readRegister(register: RegisterName): Int = when (register.group) {
        RegisterGroup.GENERAL16 -> general[register.code]
        RegisterGroup.GENERAL8 ->
            if (register.code < 4) general[register.code] and 0xFF
            else (general[register.code - 4] shr 8) and 0xFF
        RegisterGroup.SEGMENT -> segments[register.code]
    }

    fun writeRegister(register: RegisterName, value: Int) {
        when (register.group) {
            RegisterGroup.GENERAL16 -> general[register.code] = value and 0xFFFF
            RegisterGroup.GENERAL8 -> {
                val slot = register.code and 3
                val byte = value and 0xFF
                general[slot] = if (register.code < 4) {
                    (general[slot] and 0xFF00) or byte
                } else {
                    (general[slot] and 0x00FF) or (byte shl 8)
                }
            }
            RegisterGroup.SEGMENT -> segments[register.code] = value and 0xFFFF
        }
    }

    fun flag(mask: Int): Boolean = (flags and mask) != 0

    fun setFlag(mask: Int, on: Boolean) {
        flags = if (on) flags or mask else flags and mask.inv()
    }

    fun linearAddress(segment: Int, offset: Int): Int =
        (((segment and 0xFFFF) shl 4) + (offset and 0xFFFF)) and 0xFFFFF

    fun readByte(segment: Int, offset: Int): Int =
        memory[linearAddress(segment, offset)].toInt() and 0xFF

    fun writeByte(segment: Int, offset: Int, value: Int) {
        val lin = linearAddress(segment, offset)
        if (lin >= VIDEO_START && lin < VIDEO_END) videoTouched = true
        memory[lin] = value.toByte()
    }

    // offset FFFFh: el byte alto sale de 0000h del mismo segmento
    fun readWord(segment: Int, offset: Int): Int =
        readByte(segment, offset) or (readByte(segment, offset + 1) shl 8)

    fun writeWord(segment: Int, offset: Int, value: Int) {
        writeByte(segment, offset, value and 0xFF)
        writeByte(segment, offset + 1, (value shr 8) and 0xFF)
    }
}