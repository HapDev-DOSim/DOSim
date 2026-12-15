package com.keylerperales07.projectmountains.resimdos.runtime.asm

import com.keylerperales07.projectmountains.resimdos.fs.VirtualFileSystemException
import com.keylerperales07.projectmountains.resimdos.runtime.ProcessContext
import com.keylerperales07.projectmountains.resimdos.runtime.ProgramFormat
import com.keylerperales07.projectmountains.resimdos.runtime.ProgramStep
import com.keylerperales07.projectmountains.resimdos.runtime.ResumableProgram

/**
 * Un archivo con FILETYPE=ASM ejecutado como programa: lee el texto,
 * lo carga como lo haría DOS con un .COM o un .EXE (según la extensión
 * del archivo) y corre instrucción por instrucción hasta que el programa
 * termine o necesite una tecla.
 *
 * Es reanudable: cuando una interrupción de teclado no tiene entrada,
 * [advance] guarda todo el estado (la máquina, la imagen del programa
 * y el búfer de salida) en [live], devuelve [ProgramStep.WaitingForKey]
 * y la consola vuelve a llamarlo cuando el usuario envía una línea. La
 * máquina no necesita "congelarse" de ninguna forma especial: su estado
 * completo ya es solo datos (registros, banderas, memoria e IP).
 */
internal class AsmProgram(
    private val sourceText: String,
    private val format: ProgramFormat
) : ResumableProgram {

    /** Todo lo que sobrevive entre un tramo de ejecución y el siguiente. */
    private class LiveProgram(
        val image: ProgramImage,
        val machine: Machine,
        val executor: InstructionExecutor,
        val console: ConsoleOutput,
        val files: FcbService
    )

    private var live: LiveProgram? = null

    /**
     * Vía síncrona (la usan los .BAT y AUTOEXEC): ahí nadie puede
     * teclear, así que si el programa pide una tecla se corta con un
     * mensaje en lugar de quedarse esperando para siempre.
     */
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
        // Si la carga falla no existe LiveProgram todavía, pero el error igual
        // necesita volcar lo que se hubiera alcanzado a imprimir: por eso la
        // consola de salida se crea aparte y se entrega a LiveProgram después.
        var console: ConsoleOutput? = live?.console
        try {
            if (format != ProgramFormat.COM && format != ProgramFormat.EXE) {
                throw AsmException("Only .COM and .EXE programs are supported")
            }

            val current = live ?: load(context).also { live = it }
            console = current.console
            return runUntilPause(current)
        } catch (e: AsmException) {
            // Primero lo que el programa alcanzó a imprimir, luego el error.
            console?.finish()
            context.writeLine(e.render())
            // Un error no debe perder lo que el programa ya escribió en sus archivos.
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

        val console = ConsoleOutput(context)
        val interrupts = InterruptHandler(machine, console, context.keyboard, files, context.shellContext.clock)
        return LiveProgram(image, machine, InstructionExecutor(machine, interrupts), console, files)
    }

    /** El texto de un archivo para INCLUDE, buscado en el directorio actual como cualquier otro archivo; null si no existe. */
    private fun readInclude(context: ProcessContext, name: String): String? = try {
        val shell = context.shellContext
        String(shell.drive.readFile(shell.resolvePath(name)))
    } catch (e: VirtualFileSystemException) {
        null
    }

    /** Corre hasta que el programa termine o una interrupción necesite el teclado. */
    private fun runUntilPause(current: LiveProgram): ProgramStep {
        val machine = current.machine
        var steps = 0L
        var lastLine = 0

        while (true) {
            // La consola corre cada tramo en el hilo principal: sin este tope, un JMP a sí
            // mismo congelaría la app hasta que Android la mate por no responder (ANR).
            // El conteo es por tramo, no total: cada vez que el programa cede el hilo
            // para esperar una tecla, el tope vuelve a empezar. Se quita cuando la
            // máquina corra fuera del hilo principal.
            if (++steps > MAX_STEPS) throw AsmException("Program exceeded the step limit", lastLine)

            val segment = machine.readRegister(RegisterName.CS)

            // Las instrucciones no están en memoria, así que el INT 20h del PSP hay que
            // reconocerlo por la dirección: llegar a PSP:0000 (con un RET en un .COM o un
            // RETF en un .EXE) equivale a ejecutarlo.
            if (segment == ImageLoader.PSP_SEGMENT && machine.ip == PSP_EXIT_OFFSET) return finishProgram(current)

            val flow = if (segment == Machine.HOST_SEGMENT) {
                // Un programa encadenó a un vector sin reemplazar: el servicio lo atiende el simulador.
                current.executor.runService(lastLine)
            } else {
                val instruction = current.image.instructionAt(segment, machine.ip) ?: throw AsmException(
                    "No instruction at %04X:%04X".format(segment, machine.ip)
                )
                lastLine = instruction.line
                current.executor.execute(instruction)
            }
            // Cada vuelta de un REP cuenta como un paso más; ver InstructionExecutor.extraWork.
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
        // Los archivos que el programa dejó sin cerrar se guardan igual (DOS 1.x perdía su tamaño).
        current.files.flushAll()
        live = null
        return ProgramStep.Finished(0)
    }

    companion object {
        /** Desplazamiento del PSP donde están los bytes CD 20 (INT 20h). */
        const val PSP_EXIT_OFFSET = 0

        const val MAX_STEPS = 5_000_000L
    }
}
