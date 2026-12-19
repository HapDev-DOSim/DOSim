package com.keylerperales07.projectmountains.resimdos.runtime.asm

import com.keylerperales07.projectmountains.resimdos.fs.VirtualFileSystemException
import com.keylerperales07.projectmountains.resimdos.runtime.ProcessContext
import com.keylerperales07.projectmountains.resimdos.runtime.ProgramFormat
import com.keylerperales07.projectmountains.resimdos.runtime.ProgramStep
import com.keylerperales07.projectmountains.resimdos.runtime.ResumableProgram

internal class AsmProgram(
    private val sourceText: String,
    private val format: ProgramFormat
) : ResumableProgram {
    private class LiveProgram(
        val image: ProgramImage,
        val machine: Machine,
        val executor: InstructionExecutor,
        val console: ConsoleOutput,
        val files: FcbService,
        val video: VideoMemory
    )

    private var live: LiveProgram? = null

    override fun run(context: ProcessContext): Int {
        return when (val step = advance(context)) {
            is ProgramStep.Finished -> step.exitCode
            ProgramStep.WaitingForKey -> {
                val prompt = context.takePrompt()
                if (prompt.isNotEmpty()) context.writeLine(prompt)
                context.writeLine("Keyboard input not available")
                1
            }
        }
    }

    override fun advance(context: ProcessContext): ProgramStep {
        var console: ConsoleOutput? = live?.console
        try {
            if (format != ProgramFormat.COM && format != ProgramFormat.EXE) {
                throw AsmException("Only .COM and .EXE programs are supported")
            }

            val current = live ?: load(context).also { live = it }
            console = current.console
            val step = runUntilPause(current)

            if (context.screen == null && current.video.inUse()) context.screen = current.video
            return step
        } catch (e: AsmException) {
            console?.finish()
            context.writeLine(e.render())

            live?.files?.flushAll()
            live = null
            return ProgramStep.Finished(1)
        }
    }

    private fun load(context: ProcessContext): LiveProgram {
        val parser = AsmParser(format == ProgramFormat.EXE, ImageLoader.PSP_SEGMENT) { name -> readInclude(context, name) }
        val image = parser.parse(sourceText)

        val machine = Machine()
        val files = FcbService(machine, context, ImageLoader.PSP_SEGMENT)
        ImageLoader(machine, context, files).load(image)

        val video = VideoMemory(machine)
        val console = ConsoleOutput(context, video)
        val bios = BiosInterrupts(machine, video, context.keyboard)
        val interrupts = InterruptHandler(machine, console, context.keyboard, files, context.shellContext.clock, bios)
        return LiveProgram(image, machine, InstructionExecutor(machine, interrupts), console, files, video)
    }

    private fun readInclude(context: ProcessContext, name: String): String? = try {
        val shell = context.shellContext
        String(shell.drive.readFile(shell.resolvePath(name)))
    } catch (e: VirtualFileSystemException) {
        null
    }

    private fun runUntilPause(current: LiveProgram): ProgramStep {
        val machine = current.machine
        var steps = 0L
        var lastLine = 0

        while (true) {
            // tope por tramo: esto corre en el hilo principal y un bucle infinito daría ANR
            if (++steps > MAX_STEPS) throw AsmException("Program exceeded the step limit", lastLine)

            val segment = machine.readRegister(RegisterName.CS)

            // PSP:0000 equivale al INT 20h; las instrucciones no están en memoria
            if (segment == ImageLoader.PSP_SEGMENT && machine.ip == PSP_EXIT_OFFSET) return finishProgram(current)

            val flow = if (segment == Machine.HOST_SEGMENT) {
                current.executor.runService(lastLine)
            } else {
                val instruction = current.image.instructionAt(segment, machine.ip) ?: throw AsmException(
                    "No instruction at %04X:%04X".format(segment, machine.ip)
                )
                lastLine = instruction.line
                current.executor.execute(instruction)
            }

            steps += current.executor.takeExtraWork()

            when (flow) {
                Flow.CONTINUE -> Unit
                Flow.TERMINATE -> return finishProgram(current)
                Flow.NEEDS_KEY, Flow.IDLE -> {
                    current.console.suspendForInput()
                    return ProgramStep.WaitingForKey
                }
            }
        }
    }

    private fun finishProgram(current: LiveProgram): ProgramStep {
        current.console.finish()

        current.files.flushAll()
        live = null
        return ProgramStep.Finished(0)
    }

    companion object {
        const val PSP_EXIT_OFFSET = 0

        const val MAX_STEPS = 5_000_000L
    }
}