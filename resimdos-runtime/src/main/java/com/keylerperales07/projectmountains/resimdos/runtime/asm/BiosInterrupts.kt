package com.keylerperales07.projectmountains.resimdos.runtime.asm

import com.keylerperales07.projectmountains.resimdos.runtime.KeyboardBuffer

internal class BiosInterrupts(
    private val machine: Machine,
    private val video: VideoMemory,
    private val keys: KeyboardBuffer
) {
    private fun rd(r: RegisterName) = machine.readRegister(r)

    private fun wr(r: RegisterName, v: Int) = machine.writeRegister(r, v)

    private fun hx(v: Int): String = String.format("%02Xh", v)

    fun screen(line: Int): Flow {
        val fn = rd(RegisterName.AH)
        video.activated = true

        when (fn) {
            0x00 -> {
                val m = rd(RegisterName.AL) and 0x7F
                if (!video.setMode(m)) throw AsmException("Unsupported video mode " + hx(m), line)
            }
            0x02 -> video.moveCursor(rd(RegisterName.DH), rd(RegisterName.DL))
            0x03 -> {
                wr(RegisterName.DH, video.cursorRow)
                wr(RegisterName.DL, video.cursorCol)
                wr(RegisterName.CX, 0x0607)
            }
            0x06, 0x07 -> video.scroll(
                fn == 0x06, rd(RegisterName.AL),
                rd(RegisterName.CH), rd(RegisterName.CL),
                rd(RegisterName.DH), rd(RegisterName.DL),
                rd(RegisterName.BH)
            )
            0x08 -> {
                // en gráfico no hay forma de leer una letra del mapa de bits
                val r = video.cursorRow
                val c = video.cursorCol
                wr(RegisterName.AL, if (video.isGraphics) 0 else video.charAt(r, c))
                wr(RegisterName.AH, if (video.isGraphics) 0 else video.attrAt(r, c))
            }
            0x09 -> video.fill(rd(RegisterName.AL), rd(RegisterName.BL), rd(RegisterName.CX))
            0x0A -> video.fill(rd(RegisterName.AL), if (video.isGraphics) rd(RegisterName.BL) else -1, rd(RegisterName.CX))
            0x0B -> video.selectColors(rd(RegisterName.BH), rd(RegisterName.BL))
            0x0C -> video.plot(rd(RegisterName.CX), rd(RegisterName.DX), rd(RegisterName.AL) and 0x7F, (rd(RegisterName.AL) and 0x80) != 0)
            0x0D -> wr(RegisterName.AL, if (video.isGraphics && rd(RegisterName.CX) < 320 && rd(RegisterName.DX) < 200) video.pixel(rd(RegisterName.CX), rd(RegisterName.DX)) else 0)
            0x0E -> video.teletype(rd(RegisterName.AL))
            0x0F -> {
                wr(RegisterName.AL, video.mode)
                wr(RegisterName.AH, video.columns)
                wr(RegisterName.BH, 0)
            }
            else -> throw AsmException("Unsupported video function " + hx(fn), line)
        }
        return Flow.CONTINUE
    }

    fun keyboard(line: Int): Flow {
        val fn = rd(RegisterName.AH)
        if (fn == 0x00) {
            val k = keys.takeKey() ?: return Flow.NEEDS_KEY
            wr(RegisterName.AX, k)
            return Flow.CONTINUE
        }
        if (fn == 0x01) {
            val k = keys.peekKey()
            if (k == null) {
                machine.setFlag(Machine.ZF, true)
                return Flow.IDLE
            }
            wr(RegisterName.AX, k)
            machine.setFlag(Machine.ZF, false)
            return Flow.CONTINUE
        }
        if (fn == 0x02) {
            wr(RegisterName.AL, 0)
            return Flow.CONTINUE
        }
        throw AsmException("Unsupported keyboard function " + hx(fn), line)
    }
}
