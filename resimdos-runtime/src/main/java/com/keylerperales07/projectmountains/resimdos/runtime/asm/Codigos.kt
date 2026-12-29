package com.keylerperales07.projectmountains.resimdos.runtime.asm

// tablas que comparten el ensamblador y el decodificador; la posición es el campo del opcode
internal object Codigos {
    val ALU = listOf(Op.ADD, Op.OR, Op.ADC, Op.SBB, Op.AND, Op.SUB, Op.XOR, Op.CMP)

    val GRUPO_F6 = listOf(Op.TEST, null, Op.NOT, Op.NEG, Op.MUL, Op.IMUL, Op.DIV, Op.IDIV)

    val GIROS = listOf(Op.ROL, Op.ROR, Op.RCL, Op.RCR, Op.SHL, Op.SHR, null, Op.SAR)

    val BUCLES = listOf(Op.LOOPNE, Op.LOOPE, Op.LOOP, Op.JCXZ)

    val SUELTOS = mapOf(
        Op.NOP to 0x90, Op.CBW to 0x98, Op.CWD to 0x99, Op.WAIT to 0x9B,
        Op.PUSHF to 0x9C, Op.POPF to 0x9D, Op.SAHF to 0x9E, Op.LAHF to 0x9F,
        Op.XLAT to 0xD7, Op.INTO to 0xCE, Op.IRET to 0xCF,
        Op.HLT to 0xF4, Op.CMC to 0xF5, Op.CLC to 0xF8, Op.STC to 0xF9,
        Op.CLI to 0xFA, Op.STI to 0xFB, Op.CLD to 0xFC, Op.STD to 0xFD,
        Op.DAA to 0x27, Op.DAS to 0x2F, Op.AAA to 0x37, Op.AAS to 0x3F
    )

    val CADENAS = mapOf(Op.MOVS to 0xA4, Op.CMPS to 0xA6, Op.STOS to 0xAA, Op.LODS to 0xAC, Op.SCAS to 0xAE)

    // índice = sreg: ES, CS, SS, DS
    val PREFIJOS = intArrayOf(0x26, 0x2E, 0x36, 0x3E)

    // campo r/m en el orden de la tabla del 8086
    val BASES: List<Pair<RegisterName?, RegisterName?>> = listOf(
        RegisterName.BX to RegisterName.SI, RegisterName.BX to RegisterName.DI,
        RegisterName.BP to RegisterName.SI, RegisterName.BP to RegisterName.DI,
        RegisterName.SI to null, RegisterName.DI to null,
        RegisterName.BP to null, RegisterName.BX to null
    )
}
