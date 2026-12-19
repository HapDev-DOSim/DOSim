package com.keylerperales07.projectmountains.resimdos.runtime

class ProgramSession internal constructor(
    private val processManager: ProcessManager,
    val process: VirtualProcess,
    private val program: VirtualProgram?,
    private val context: ProcessContext
) {
    var isWaitingForKey: Boolean = false
        private set

    internal fun begin() {
        advance()
    }

    val screen: TextScreen?
        get() = context.screen

    fun supplyKey(ascii: Int, scan: Int) {
        if (!isWaitingForKey) return
        context.keyboard.pushKey(ascii, scan)
        advance()
    }

    fun takeOutput(): List<String> = context.takeNewLines()

    fun takePrompt(): String = context.takePrompt()

    fun supplyLine(line: String) {
        if (!isWaitingForKey) return
        context.keyboard.pushLine(line)
        advance()
    }

    fun abort() {
        if (!isWaitingForKey) return
        isWaitingForKey = false
        processManager.finish(process.pid, exitCode = 1, output = context.collectedOutput())
    }

    private fun advance() {
        val current = program ?: return

        val step = try {
            if (current is ResumableProgram) current.advance(context) else ProgramStep.Finished(current.run(context))
        } catch (e: Exception) {
            context.writeLine(e.message ?: "Error de ejecución")
            ProgramStep.Finished(1)
        }

        when (step) {
            is ProgramStep.Finished -> {
                isWaitingForKey = false
                processManager.finish(process.pid, step.exitCode, context.collectedOutput())
            }
            ProgramStep.WaitingForKey -> isWaitingForKey = true
        }
    }
}