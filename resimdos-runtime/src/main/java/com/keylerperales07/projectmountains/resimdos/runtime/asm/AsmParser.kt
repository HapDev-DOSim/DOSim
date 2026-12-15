package com.keylerperales07.projectmountains.resimdos.runtime.asm

import java.io.ByteArrayOutputStream

/**
 * Lee el texto de un programa ASM y lo convierte en una [ProgramImage].
 *
 * Trabaja en dos pasadas, como un ensamblador de la época:
 *  1. Recorre las líneas, separa etiqueta / mnemónico / operandos, va
 *     contando posiciones y anota dónde cae cada etiqueta. Aquí solo se
 *     pueden evaluar ORG y EQU, porque exigen valores ya conocidos.
 *  2. Con todas las etiquetas ya anotadas, evalúa cada operando. Por eso
 *     un salto hacia adelante (JMP fin ... fin:) funciona.
 *
 * Convención de operandos (la de la especificación, no la de MASM): un
 * nombre suelto vale su dirección o su constante, y solo los corchetes
 * indican memoria. Es decir, MOV DX, mensaje carga la dirección de
 * mensaje, y MOV AL, [valor] lee el byte que hay allí.
 *
 * Una instancia sirve para un solo archivo; guarda el estado de esa lectura.
 */
internal class AsmParser(
    /** La extensión del archivo decide el modelo de memoria: .EXE (varios segmentos) o .COM (uno solo). */
    private val isExe: Boolean,

    /** Segmento del PSP. Un .COM se carga justo ahí; los segmentos de un .EXE van 16 párrafos después. */
    private val loadSegment: Int,

    /** Entrega el texto de un archivo para INCLUDE, o null si no existe. El parser no sabe de discos. */
    private val includeLoader: (String) -> String? = { null }
) {

    /**
     * Un segmento mientras se lee el archivo. [counter] es su contador de posiciones; [base] se
     * asigna al colocar todos los segmentos, cuando ya se sabe cuánto mide cada uno. Un .COM tiene
     * uno solo, sin nombre mientras el programa no lo declare con SEGMENT.
     */
    private class SegmentBuilder(var name: String, val index: Int, val isStack: Boolean, var counter: Int) {
        var base = 0
    }

    private class PendingCode(
        val line: Int,
        val source: String?,
        val segmentIndex: Int,
        val address: Int,
        val entry: OpcodeEntry,
        val repeat: RepeatPrefix,
        val operands: List<RawOperand>
    )

    private sealed class DataElement {
        class Text(val chars: String) : DataElement()
        class Value(val expr: Expr) : DataElement()
        object Blank : DataElement()

        /** "n DUP (...)": el contenido entre paréntesis repetido [count] veces. */
        class Repeat(val count: Int, val elements: List<DataElement>) : DataElement()
    }

    /** [unit] es lo que mide cada valor: 1 byte (DB), 2 (DW) o 4 (DD). */
    private class PendingData(
        val line: Int,
        val source: String?,
        val segmentIndex: Int,
        val address: Int,
        val unit: Int,
        val elements: List<DataElement>
    )

    private class Macro(val params: List<String>, val locals: List<String>, val body: List<String>)

    /** Una macro mientras se lee su cuerpo, entre "nombre MACRO" y ENDM. */
    private class MacroBuilder(val name: String, val params: List<String>, val startLine: Int) {
        val locals = mutableListOf<String>()
        val body = mutableListOf<String>()
    }

    private val symbols = mutableMapOf<String, Int>()

    /** En qué segmento está cada etiqueta (por índice). Las constantes de EQU no aparecen aquí. */
    private val symbolSegments = mutableMapOf<String, Int>()

    /** Etiquetas de procedimientos declarados PROC FAR: se llaman siempre como lejanos. */
    private val farProcedures = mutableSetOf<String>()

    private val pendingCode = mutableListOf<PendingCode>()
    private val pendingData = mutableListOf<PendingData>()
    private var originDeclared = false

    private val segmentList = mutableListOf<SegmentBuilder>()

    /** El segmento abierto. En un .COM siempre hay uno (el implícito); en un .EXE, solo entre SEGMENT y ENDS. */
    private var openSegment: SegmentBuilder? = null
    private var segmentOpenLine = 0

    /** Un .COM puede envolver su código en un SEGMENT/ENDS (la plantilla clásica de MASM): se recuerda el nombre. */
    private var comSegmentDeclared = false
    private var comSegmentOpen = false

    /** Nombres de segmentos usados en ASSUME: se comprueban al final, cuando ya existen todos. */
    private val assumptions = mutableListOf<Triple<String, Int, String?>>()

    private var ended = false
    private var endLabel: String? = null
    private var endLine = 0
    private var endSource: String? = null

    /** Verdadero cuando ya se colocaron los segmentos: solo entonces un nombre de segmento tiene valor. */
    private var layoutDone = false

    init {
        if (!isExe) {
            segmentList += SegmentBuilder("", 0, false, COM_ORIGIN)
            openSegment = segmentList[0]
        }
    }

    /** Contador de posiciones del segmento abierto (0 fuera de uno, donde solo se admiten constantes). */
    private var counter: Int
        get() = openSegment?.counter ?: 0
        set(value) {
            openSegment?.counter = value
        }

    private val macros = mutableMapOf<String, Macro>()
    private var macroBuilder: MacroBuilder? = null
    private var expansionDepth = 0

    /** Cuántas macros se han expandido: da un número distinto a las etiquetas LOCAL de cada expansión. */
    private var expansionCount = 0

    /** Procedimientos abiertos con PROC y todavía sin ENDP: nombre y línea. */
    private val openProcedures = mutableListOf<Triple<String, Int, Boolean>>()

    /** Archivo que se está leyendo: null es el principal; otro nombre, un INCLUDE. */
    private var currentSource: String? = null
    private var includeDepth = 0

    fun parse(source: String): ProgramImage {
        readSource(source, null)
        macroBuilder?.let { throw AsmException("Missing ENDM", it.startLine) }
        openProcedures.firstOrNull()?.let { throw AsmException("Missing ENDP", it.second) }
        if (isExe && openSegment != null) throw AsmException("Missing ENDS", segmentOpenLine)
        if (!isExe && comSegmentOpen) throw AsmException("Missing ENDS", segmentOpenLine)
        return resolve()
    }

    /**
     * Lee un archivo de texto: el principal ([name] null) o uno traído con
     * INCLUDE. Un error de un archivo incluido se marca con su nombre, para
     * no confundir su número de línea con uno del principal.
     */
    private fun readSource(source: String, name: String?) {
        val outer = currentSource
        currentSource = name
        try {
            for ((index, rawLine) in source.split('\n').withIndex()) {
                // END termina el ensamblado: lo que siga en el archivo no se lee.
                if (ended) break
                val text = removeComment(rawLine.trimEnd('\r')).trim()
                if (text.isEmpty()) continue
                // La línea 1 solo anuncia el tipo; el cargador ya la leyó. Se salta SIN
                // quitarla del texto para que los números de línea de los errores
                // coincidan con los del archivo.
                if (index == 0 && text.replace(" ", "").uppercase() == "FILETYPE=ASM") continue
                readLine(text, index + 1)
            }
        } catch (e: AsmException) {
            if (name != null && e.source == null) throw AsmException(e.reason, e.line, name)
            throw e
        } finally {
            currentSource = outer
        }
    }

    // ---------------------------------------------------------------- primera pasada

    private fun readLine(text: String, line: Int) {
        // Entre "nombre MACRO" y ENDM las líneas no se ejecutan ni se validan: se guardan.
        if (macroBuilder != null) {
            collectMacroLine(text, line)
            return
        }

        var rest = text
        var label: String? = null

        val firstEnd = rest.indexOfFirst { it.isWhitespace() || it == ':' }
        val first = if (firstEnd < 0) rest else rest.substring(0, firstEnd)

        if (firstEnd >= 0 && rest[firstEnd] == ':') {
            label = first
            rest = rest.substring(firstEnd + 1).trim()
        } else if (!isKnownWord(first)) {
            // Etiqueta sin dos puntos (msg DB '...'): solo es válida si después viene
            // una instrucción o directiva; si no, la palabra es un mnemónico mal escrito.
            val afterFirst = rest.substring(first.length).trim()
            val second = afterFirst.takeWhile { !it.isWhitespace() }
            if (!isKnownWord(second)) throw AsmException("Unknown instruction", line)
            label = first
            rest = afterFirst
        }

        if (label != null) checkLabelName(label, line)

        if (rest.isEmpty()) {
            if (label != null) defineLabel(label, line)
            return
        }

        val word = rest.takeWhile { !it.isWhitespace() }
        val mnemonic = word.uppercase()
        val operandText = rest.substring(word.length).trim()

        when (mnemonic) {
            "EQU" -> {
                if (label == null || operandText.isEmpty()) throw AsmException("Syntax error", line)
                define(label, evaluate(parseExpression(operandText, line), counter, line), line)
            }
            "ORG" -> {
                // En un .EXE cada segmento empieza en 0 y lo coloca el cargador: no hay dirección de carga que declarar.
                if (isExe || label != null || originDeclared || pendingCode.isNotEmpty() || pendingData.isNotEmpty()) {
                    throw AsmException("Syntax error", line)
                }
                val value = evaluate(parseExpression(operandText, line), counter, line)
                // Un .COM siempre carga en 100h: el cargador arranca con IP = 100h.
                if (value != COM_ORIGIN) throw AsmException("Invalid operand", line)
                originDeclared = true
            }
            "DB", "DW", "DD" -> {
                if (label != null) defineLabel(label, line)
                val unit = when (mnemonic) {
                    "DB" -> 1
                    "DW" -> 2
                    else -> 4
                }
                readData(unit, operandText, line)
            }
            "MACRO" -> {
                if (label == null) throw AsmException("Syntax error", line)
                startMacro(label, operandText, line)
            }
            // Un ENDM que llega aquí no tiene MACRO que cerrar.
            "ENDM" -> throw AsmException("Syntax error", line)
            "PROC" -> {
                if (label == null) throw AsmException("Syntax error", line)
                val kind = operandText.uppercase()
                if (kind.isNotEmpty() && kind != "NEAR" && kind != "FAR") throw AsmException("Syntax error", line)
                defineLabel(label, line)
                if (kind == "FAR") farProcedures += label.uppercase()
                openProcedures += Triple(label.uppercase(), line, kind == "FAR")
            }
            "ENDP" -> {
                val open = openProcedures.removeLastOrNull()
                if (label == null || open == null || open.first != label.uppercase()) {
                    throw AsmException("Syntax error", line)
                }
            }
            "SEGMENT" -> openSegmentDirective(label, operandText, line)
            "ENDS" -> closeSegmentDirective(label, line)
            "ASSUME" -> readAssume(operandText, line)
            "END" -> {
                if (label != null) throw AsmException("Syntax error", line)
                ended = true
                endLabel = operandText.trim().uppercase().ifEmpty { null }
                endLine = line
                endSource = currentSource
            }
            "INCLUDE" -> {
                if (label != null || operandText.isEmpty()) throw AsmException("Syntax error", line)
                includeFile(operandText.trim().trim('"', '\''), line)
            }
            else -> {
                if (label != null) defineLabel(label, line)
                val macro = macros[mnemonic]
                val prefix = OpcodeTable.repeatPrefix(mnemonic)
                when {
                    macro != null -> expandMacro(macro, operandText, line)
                    // LOCK solo bloquea el bus en un multiprocesador: aquí no cambia nada.
                    mnemonic == "LOCK" -> readPrefixed(operandText, line, RepeatPrefix.NONE)
                    prefix != null -> readPrefixed(operandText, line, prefix)
                    else -> readInstruction(mnemonic, operandText, line, RepeatPrefix.NONE)
                }
            }
        }
    }

    /** REP MOVSB, LOCK XCHG...: el prefijo y la instrucción van en la misma línea. */
    private fun readPrefixed(text: String, line: Int, repeat: RepeatPrefix) {
        val inner = text.takeWhile { !it.isWhitespace() }
        if (inner.isEmpty()) throw AsmException("Syntax error", line)
        readInstruction(inner.uppercase(), text.substring(inner.length).trim(), line, repeat)
    }

    // ---------------------------------------------------------------- macros e INCLUDE

    private fun startMacro(name: String, parameterText: String, line: Int) {
        val key = name.uppercase()
        if (macros.containsKey(key) || symbols.containsKey(key)) throw AsmException("Duplicate symbol", line)

        val params = if (parameterText.isEmpty()) emptyList() else splitList(parameterText, line)
        for (param in params) {
            if (!LABEL_PATTERN.matches(param) || RegisterName.fromText(param) != null || isKnownWord(param)) {
                throw AsmException("Syntax error", line)
            }
        }
        macroBuilder = MacroBuilder(key, params, line)
    }

    private fun collectMacroLine(text: String, line: Int) {
        val builder = checkNotNull(macroBuilder)
        val word = text.takeWhile { !it.isWhitespace() }.uppercase()
        val rest = text.substring(word.length).trim()
        val restUpper = rest.uppercase()

        when {
            word == "ENDM" -> {
                macros[builder.name] = Macro(builder.params, builder.locals.toList(), builder.body.toList())
                macroBuilder = null
            }
            // LOCAL declara etiquetas que cada expansión renombra, para que dos llamadas no choquen.
            word == "LOCAL" -> {
                val names = splitList(rest, line)
                if (names.any { !LABEL_PATTERN.matches(it) }) throw AsmException("Syntax error", line)
                builder.locals += names
            }
            restUpper == "MACRO" || restUpper.startsWith("MACRO ") -> throw AsmException("Syntax error", line)
            else -> builder.body += text
        }
    }

    /**
     * Sustituye cada parámetro por su argumento (texto tal cual, sin evaluar)
     * y lee las líneas resultantes como si estuvieran escritas en el lugar de
     * la llamada. Los errores citan la línea de la llamada.
     */
    private fun expandMacro(macro: Macro, argumentText: String, line: Int) {
        val arguments = if (argumentText.isEmpty()) emptyList() else splitList(argumentText, line)
        if (arguments.size > macro.params.size) throw AsmException("Invalid operand", line)
        if (expansionDepth >= MAX_MACRO_DEPTH) throw AsmException("Macro nesting too deep", line)

        expansionCount++
        val values = HashMap<String, String>()
        for ((index, name) in macro.params.withIndex()) values[name.uppercase()] = arguments.getOrElse(index) { "" }
        for (name in macro.locals) values[name.uppercase()] = "@@${expansionCount}_$name"

        expansionDepth++
        for (bodyLine in macro.body) {
            val expanded = substitute(bodyLine, values).trim()
            if (expanded.isNotEmpty()) readLine(expanded, line)
        }
        expansionDepth--
    }

    /** Reemplaza palabras completas fuera de comillas; los números (0Ah, 10) se copian enteros para no tocar un "Ah" dentro de un hexadecimal. */
    private fun substitute(text: String, values: Map<String, String>): String {
        val out = StringBuilder()
        var quote: Char? = null
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (quote != null) {
                out.append(ch)
                if (ch == quote) quote = null
                i++
            } else if (ch == '\'' || ch == '"') {
                quote = ch
                out.append(ch)
                i++
            } else if (ch.isLetterOrDigit() || ch == '_' || ch == '@') {
                var end = i
                while (end < text.length && (text[end].isLetterOrDigit() || text[end] == '_' || text[end] == '@')) end++
                val word = text.substring(i, end)
                out.append(if (ch.isDigit()) word else values[word.uppercase()] ?: word)
                i = end
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }

    private fun includeFile(name: String, line: Int) {
        if (includeDepth >= MAX_INCLUDE_DEPTH) throw AsmException("Include nesting too deep", line)
        val text = includeLoader(name) ?: throw AsmException("Include file not found", line)
        includeDepth++
        readSource(text, name.uppercase())
        includeDepth--
    }

    private fun readInstruction(mnemonic: String, operandText: String, line: Int, repeat: RepeatPrefix) {
        val written = OpcodeTable.find(mnemonic)
        if (written == null) {
            // Distinguir "no existe" de "existe en el 8086 pero aún no toca" ayuda a
            // saber si el error es del programa o del avance del roadmap.
            if (OpcodeTable.isPending(mnemonic)) throw AsmException("Not supported yet", line)
            throw AsmException("Unknown instruction", line)
        }
        // Dentro de un PROC FAR, MASM ensambla RET como RETF: así terminan casi todos los .EXE.
        val entry = if (written.op == Op.RET && openProcedures.lastOrNull()?.third == true) {
            checkNotNull(OpcodeTable.find("RETF"))
        } else {
            written
        }
        val segment = currentSegment(line)
        // REP delante de algo que no es una instrucción de cadena (REP NOP) no tiene sentido.
        if (repeat != RepeatPrefix.NONE && !entry.acceptsRepeat) throw AsmException("Syntax error", line)

        val operands = if (operandText.isEmpty()) {
            emptyList()
        } else {
            splitList(operandText, line).map { readOperand(it, line) }
        }
        pendingCode += PendingCode(line, currentSource, segment.index, segment.counter, entry, repeat, operands)
        advance(INSTRUCTION_SLOT_BYTES.toLong(), line)
    }

    private fun readData(unit: Int, operandText: String, line: Int) {
        if (operandText.isEmpty()) throw AsmException("Syntax error", line)

        val segment = currentSegment(line)
        val elements = splitList(operandText, line).map { readDataElement(it, unit, line) }
        pendingData += PendingData(line, currentSource, segment.index, segment.counter, unit, elements)
        advance(sizeOfAll(elements, unit), line)
    }

    private fun readDataElement(piece: String, unit: Int, line: Int): DataElement {
        if (piece == "?") return DataElement.Blank

        val quoted = readQuoted(piece)
        if (quoted != null && unit == 1) {
            if (quoted.isEmpty() || quoted.any { it.code > 0xFF }) throw AsmException("Invalid operand", line)
            return DataElement.Text(quoted)
        }

        val duplicate = if (quoted == null) DUP_PATTERN.matchEntire(piece) else null
        if (duplicate != null) {
            // El número de repeticiones tiene que conocerse ya: de él depende cuánto mide el dato.
            val count = evaluate(parseExpression(duplicate.groupValues[1], line), counter, line)
            if (count < 0) throw AsmException("Invalid operand", line)
            val inner = splitList(duplicate.groupValues[2], line).map { readDataElement(it, unit, line) }
            return DataElement.Repeat(count, inner)
        }
        return DataElement.Value(parseExpression(piece, line))
    }

    /** Bytes que ocupa un elemento. Los DUP se recortan a un tope: basta con saber que ya no caben. */
    private fun sizeOf(element: DataElement, unit: Int): Long = when (element) {
        is DataElement.Text -> element.chars.length.toLong()
        is DataElement.Repeat -> minOf(element.count.toLong() * sizeOfAll(element.elements, unit), SIZE_CAP)
        else -> unit.toLong()
    }

    private fun sizeOfAll(elements: List<DataElement>, unit: Int): Long =
        elements.fold(0L) { total, element -> total + sizeOf(element, unit) }

    private fun advance(bytes: Long, line: Int) {
        // Un .COM deja el final del segmento para la pila; un segmento de .EXE puede llenar los 64 KB.
        val limit = if (isExe) 0x10000 else MAX_END_OFFSET
        if (counter + bytes > limit) throw AsmException("Program too large", line)
        counter += bytes.toInt()
    }

    private fun define(name: String, value: Int, line: Int) {
        val key = name.uppercase()
        if (symbols.containsKey(key) || segmentList.any { it.name.isNotEmpty() && it.name.uppercase() == key }) {
            throw AsmException("Duplicate symbol", line)
        }
        symbols[key] = value
    }

    /** Una etiqueta vale la posición actual y recuerda en qué segmento está (hace falta para los saltos lejanos). */
    private fun defineLabel(name: String, line: Int) {
        val segment = currentSegment(line)
        define(name, segment.counter, line)
        symbolSegments[name.uppercase()] = segment.index
    }

    /** El código y los datos de un .EXE solo caben dentro de un SEGMENT; fuera de uno solo van constantes (EQU) y macros. */
    private fun currentSegment(line: Int): SegmentBuilder =
        openSegment ?: throw AsmException("Statement outside of segment", line)

    // ---------------------------------------------------------------- segmentos

    /** "nombre SEGMENT [STACK] [PARA|BYTE|WORD|PAGE|PUBLIC] ['CLASE']": los atributos de alineación y clase se aceptan y se ignoran, porque el cargador siempre alinea a párrafo. */
    private fun openSegmentDirective(label: String?, attributes: String, line: Int) {
        if (label == null) throw AsmException("Syntax error", line)
        var stack = false
        for (token in attributes.split(' ', '\t').filter { it.isNotEmpty() }) {
            when {
                token.uppercase() == "STACK" -> stack = true
                token.uppercase() in SEGMENT_ATTRIBUTES -> Unit
                token.startsWith("'") || token.startsWith("\"") -> Unit
                else -> throw AsmException("Syntax error", line)
            }
        }
        val key = label.uppercase()

        if (!isExe) {
            // En un .COM el segmento es uno solo: SEGMENT/ENDS solo lo envuelven, como en la plantilla clásica de MASM.
            if (comSegmentDeclared || stack) throw AsmException("Segments not allowed in COM", line)
            if (symbols.containsKey(key) || macros.containsKey(key)) throw AsmException("Duplicate symbol", line)
            comSegmentDeclared = true
            comSegmentOpen = true
            segmentOpenLine = line
            segmentList[0].name = label
            return
        }

        if (openSegment != null) throw AsmException("Syntax error", line)
        val existing = segmentList.firstOrNull { it.name.uppercase() == key }
        if (existing != null) {
            // Reabrir un segmento sigue donde quedó: así un mismo segmento puede escribirse en trozos.
            openSegment = existing
        } else {
            if (symbols.containsKey(key) || macros.containsKey(key)) throw AsmException("Duplicate symbol", line)
            val created = SegmentBuilder(label, segmentList.size, stack, 0)
            segmentList += created
            openSegment = created
        }
        segmentOpenLine = line
    }

    private fun closeSegmentDirective(label: String?, line: Int) {
        if (label == null) throw AsmException("Syntax error", line)
        if (!isExe) {
            if (!comSegmentOpen || segmentList[0].name.uppercase() != label.uppercase()) throw AsmException("Syntax error", line)
            comSegmentOpen = false
            return
        }
        val open = openSegment
        if (open == null || open.name.uppercase() != label.uppercase()) throw AsmException("Syntax error", line)
        if (openProcedures.isNotEmpty()) throw AsmException("Missing ENDP", openProcedures.last().second)
        openSegment = null
    }

    /**
     * "ASSUME CS:CODIGO, DS:DATOS": en MASM le dice al ensamblador qué segmento cree que hay en
     * cada registro. Aquí se comprueba que los nombres existan y nada más: la dirección de
     * una variable siempre se toma con el DS que tenga el programa al ejecutarla.
     */
    private fun readAssume(text: String, line: Int) {
        if (text.isEmpty()) throw AsmException("Syntax error", line)
        for (piece in splitList(text, line)) {
            val match = ASSUME_PATTERN.matchEntire(piece) ?: throw AsmException("Syntax error", line)
            assumptions += Triple(match.groupValues[2].uppercase(), line, currentSource)
        }
    }

    private fun checkLabelName(label: String, line: Int) {
        val key = label.uppercase()
        if (!LABEL_PATTERN.matches(label) ||
            RegisterName.fromText(key) != null ||
            isKnownWord(key) ||
            key == "OFFSET" || key == "PTR" || key == "BYTE" || key == "WORD"
        ) {
            throw AsmException("Syntax error", line)
        }
    }

    private fun isKnownWord(word: String): Boolean {
        val key = word.uppercase()
        return key in DIRECTIVES || key in macros || OpcodeTable.find(key) != null ||
            OpcodeTable.isPending(key) || OpcodeTable.repeatPrefix(key) != null
    }

    // ---------------------------------------------------------------- segunda pasada

    private fun resolve(): ProgramImage {
        layoutSegments()
        for ((target, line, source) in assumptions) {
            if (target != "NOTHING" && segmentList.none { it.name.isNotEmpty() && it.name.uppercase() == target }) {
                throw AsmException("Undefined symbol", line, source)
            }
        }

        val instructions = segmentList.map { HashMap<Int, Instruction>() }
        for (item in pendingCode) {
            instructions[item.segmentIndex][item.address] = attributing(item.source) { buildInstruction(item) }
        }
        val blocks = segmentList.map { mutableListOf<DataBlock>() }
        for (item in pendingData) {
            blocks[item.segmentIndex].add(attributing(item.source) { buildData(item) })
        }

        val segments = segmentList.mapIndexed { index, segment ->
            ImageSegment(segment.name, segment.base, segment.counter, segment.isStack, blocks[index], instructions[index])
        }

        val (entrySegment, entryOffset) = resolveEntry()
        return if (isExe) {
            val stack = segmentList.firstOrNull { it.isStack } ?: throw AsmException("No stack segment")
            // La pila crece hacia abajo desde el final del segmento: SP arranca en su tamaño.
            ProgramImage(true, segments, entrySegment, entryOffset, stack.base, stack.counter and 0xFFFF)
        } else {
            ProgramImage(false, segments, entrySegment, entryOffset, entrySegment, 0xFFFE)
        }
    }

    /**
     * Coloca los segmentos como lo hace el cargador de DOS: en el orden en que se declararon,
     * cada uno en el párrafo siguiente al fin del anterior. Hasta que esto ocurre, el nombre
     * de un segmento no tiene valor, y por eso un EQU o un DUP no pueden usarlo.
     */
    private fun layoutSegments() {
        var next = if (isExe) loadSegment + ImageLoader.PSP_PARAGRAPHS else loadSegment
        for (segment in segmentList) {
            segment.base = next
            if (isExe) next += (segment.counter + 15) / 16
            if (next > ImageLoader.MEMORY_TOP_SEGMENT) throw AsmException("Program too large")
        }
        layoutDone = true
    }

    /** El punto de entrada: la etiqueta de END (obligatoria en un .EXE) o, en un .COM, el comienzo del programa. */
    private fun resolveEntry(): Pair<Int, Int> {
        val label = endLabel
        if (!isExe) {
            if (label != null && attributing(endSource) { evaluate(Expr.Symbol(label), 0, endLine) } != COM_ORIGIN) {
                throw AsmException("Invalid operand", endLine, endSource)
            }
            return segmentList[0].base to COM_ORIGIN
        }

        if (!ended) throw AsmException("Missing END")
        if (label == null) throw AsmException("No entry point", endLine, endSource)
        val offset = symbols[label] ?: throw AsmException("Undefined symbol", endLine, endSource)
        val index = symbolSegments[label] ?: throw AsmException("Invalid operand", endLine, endSource)
        return segmentList[index].base to offset
    }

    /** Valor de un nombre de segmento: su dirección de segmento. Solo existe después de colocarlos. */
    private fun segmentBase(key: String): Int? {
        if (!layoutDone) return null
        return segmentList.firstOrNull { it.name.isNotEmpty() && it.name.uppercase() == key }?.base
    }

    /** En la segunda pasada un error ya no sabe de qué archivo venía la línea: se le agrega aquí. */
    private fun <T> attributing(source: String?, block: () -> T): T {
        try {
            return block()
        } catch (e: AsmException) {
            if (source != null && e.source == null) throw AsmException(e.reason, e.line, source)
            throw e
        }
    }

    private fun evaluate(expr: Expr, here: Int, line: Int): Int = when (expr) {
        is Expr.Literal -> expr.value
        is Expr.Symbol -> symbols[expr.name] ?: segmentBase(expr.name) ?: throw AsmException("Undefined symbol", line)
        is Expr.Here -> here
        is Expr.Negate -> -evaluate(expr.inner, here, line)
        is Expr.Binary -> {
            val left = evaluate(expr.left, here, line)
            val right = evaluate(expr.right, here, line)
            when (expr.operator) {
                '+' -> left + right
                '-' -> left - right
                '*' -> left * right
                else -> {
                    if (right == 0) throw AsmException("Division by zero", line)
                    left / right
                }
            }
        }
    }

    private fun buildData(item: PendingData): DataBlock {
        val buffer = ByteArrayOutputStream()
        writeElements(item, item.elements, buffer)
        return DataBlock(item.address, buffer.toByteArray())
    }

    private fun writeElements(item: PendingData, elements: List<DataElement>, buffer: ByteArrayOutputStream) {
        for (element in elements) {
            when (element) {
                is DataElement.Text -> element.chars.forEach { buffer.write(it.code) }
                is DataElement.Blank -> repeat(item.unit) { buffer.write(0) }
                is DataElement.Repeat -> repeat(element.count) { writeElements(item, element.elements, buffer) }
                is DataElement.Value -> {
                    val value = evaluate(element.expr, item.address, item.line)
                    val allowed = when (item.unit) {
                        1 -> -0x80..0xFF
                        2 -> -0x8000..0xFFFF
                        else -> Int.MIN_VALUE..Int.MAX_VALUE
                    }
                    if (value !in allowed) throw AsmException("Invalid operand", item.line)
                    // Primero el byte bajo: así se guardan las palabras y dobles palabras en el 8086.
                    for (i in 0 until item.unit) buffer.write((value shr (8 * i)) and 0xFF)
                }
            }
        }
    }

    private fun buildInstruction(item: PendingCode): Instruction {
        val operands = item.operands.map { resolveOperand(it, item) }
        val width = OpcodeTable.checkOperands(item.entry, operands, item.line)
        return Instruction(item.line, item.address, item.entry.op, item.entry.condition, operands, width, item.repeat)
    }

    private fun resolveOperand(raw: RawOperand, item: PendingCode): Operand {
        val line = item.line
        return when (raw) {
            is RawOperand.Register -> Operand.Register(raw.register)
            is RawOperand.Memory -> Operand.Memory(
                base = raw.base,
                offset = raw.address?.let { evaluate(it, item.address, line) and 0xFFFF } ?: 0,
                segment = raw.segment ?: RegisterName.DS,
                width = raw.width
            )
            is RawOperand.Far -> farPointerOf(raw.expr, line)
            is RawOperand.Immediate -> {
                val name = (raw.expr as? Expr.Symbol)?.name
                val isBranch = item.entry.form == OperandForm.BRANCH || item.entry.form == OperandForm.JUMP_LABEL
                if (name != null && isBranch && symbolSegments.containsKey(name)) {
                    // Un procedimiento FAR se llama siempre como lejano, esté donde esté.
                    if (item.entry.form == OperandForm.BRANCH && name in farProcedures) return farPointerOf(raw.expr, line)
                    // Un salto cercano no puede cambiar de segmento: para eso están JMP FAR y CALL FAR.
                    if (symbolSegments[name] != item.segmentIndex) throw AsmException("Target in another segment", line)
                }
                Operand.Immediate(evaluate(raw.expr, item.address, line))
            }
        }
    }

    /** JMP FAR etiqueta: el segmento es donde el cargador puso la etiqueta y el desplazamiento, su posición dentro de él. */
    private fun farPointerOf(expr: Expr, line: Int): Operand.FarPointer {
        val name = (expr as? Expr.Symbol)?.name ?: throw AsmException("Invalid operand", line)
        val offset = symbols[name] ?: throw AsmException("Undefined symbol", line)
        val index = symbolSegments[name] ?: throw AsmException("Invalid operand", line)
        return Operand.FarPointer(segmentList[index].base, offset)
    }

    // ---------------------------------------------------------------- lectura de operandos

    private fun readOperand(text: String, line: Int): RawOperand {
        var body = text.trim()
        var width: Int? = null
        var segment: RegisterName? = null
        var far = false

        // SHORT y NEAR orientan al ensamblador en saltos reales; aquí no cambian nada.
        JUMP_HINT.find(body)?.let { body = body.substring(it.value.length).trim() }

        // FAR (o FAR PTR) pide un salto o llamada lejanos: sobre una etiqueta, a otro segmento;
        // sobre memoria, a una doble palabra con el desplazamiento y el segmento.
        FAR_HINT.find(body)?.let {
            far = true
            body = body.substring(it.value.length).trim()
        }

        PTR_PREFIX.find(body)?.let {
            width = when (it.groupValues[1].uppercase()) {
                "BYTE" -> 8
                "WORD" -> 16
                else -> 32
            }
            body = body.substring(it.value.length).trim()
        }

        SEGMENT_PREFIX.find(body)?.let {
            segment = RegisterName.fromText(it.groupValues[1])
            body = body.substring(it.value.length).trim()
            if (!body.startsWith("[")) throw AsmException("Invalid operand", line)
        }

        if (body.startsWith("[")) {
            if (!body.endsWith("]")) throw AsmException("Syntax error", line)
            return readMemory(body.substring(1, body.length - 1).trim(), if (far) 32 else width, segment, line)
        }
        // BYTE/WORD/DWORD PTR y los prefijos de segmento solo tienen sentido sobre memoria.
        if (width != null || segment != null) throw AsmException("Invalid operand", line)

        RegisterName.fromText(body)?.let {
            if (far) throw AsmException("Invalid operand", line)
            return RawOperand.Register(it)
        }
        val expr = parseExpression(body, line)
        return if (far) RawOperand.Far(expr) else RawOperand.Immediate(expr)
    }

    private fun readMemory(inner: String, width: Int?, segment: RegisterName?, line: Int): RawOperand {
        if (inner.isEmpty()) throw AsmException("Syntax error", line)

        val registersInside = NAME_TOKEN.findAll(inner)
            .map { it.value.uppercase() }
            .filter { RegisterName.fromText(it) != null }
            .toList()

        if (registersInside.isEmpty()) {
            return RawOperand.Memory(null, parseExpression(inner, line), width, segment)
        }

        // v0.4 solo admite [BX], [SI] y [DI]; sumas con desplazamiento o BP quedan fuera.
        val only = registersInside.singleOrNull()
        if (only == null || inner.uppercase() != only || only !in INDIRECT_BASES) {
            throw AsmException("Invalid operand", line)
        }
        return RawOperand.Memory(RegisterName.fromText(only), null, width, segment)
    }

    private fun parseExpression(text: String, line: Int): Expr = ExprReader(text, line).readAll()

    // ---------------------------------------------------------------- utilidades de texto

    /** Quita el comentario (desde ";") sin cortar un ";" que esté dentro de una cadena. */
    private fun removeComment(text: String): String {
        var quote: Char? = null
        for ((i, ch) in text.withIndex()) {
            if (quote != null) {
                if (ch == quote) quote = null
            } else if (ch == '\'' || ch == '"') {
                quote = ch
            } else if (ch == ';') {
                return text.substring(0, i)
            }
        }
        return text
    }

    /** Parte "a, b, c" en piezas, sin romper comas dentro de comillas, corchetes o paréntesis. */
    private fun splitList(text: String, line: Int): List<String> {
        val pieces = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var depth = 0

        for (ch in text) {
            if (quote != null) {
                current.append(ch)
                if (ch == quote) quote = null
            } else if (ch == '\'' || ch == '"') {
                current.append(ch)
                quote = ch
            } else if (ch == '[' || ch == '(') {
                depth++
                current.append(ch)
            } else if (ch == ']' || ch == ')') {
                depth--
                current.append(ch)
            } else if (ch == ',' && depth == 0) {
                pieces += current.toString().trim()
                current.setLength(0)
            } else {
                current.append(ch)
            }
        }
        pieces += current.toString().trim()

        if (quote != null || depth != 0 || pieces.any { it.isEmpty() }) throw AsmException("Syntax error", line)
        return pieces
    }

    /** Si todo el texto es UNA cadena entre comillas ('Hola' o "Hola"), devuelve su contenido; si no, null. Una comilla doble dentro ('It''s') cuenta como una. */
    private fun readQuoted(text: String): String? {
        if (text.length < 2) return null
        val quote = text[0]
        if (quote != '\'' && quote != '"') return null

        val content = StringBuilder()
        var i = 1
        while (i < text.length) {
            val ch = text[i]
            if (ch == quote) {
                if (i + 1 < text.length && text[i + 1] == quote) {
                    content.append(quote)
                    i += 2
                    continue
                }
                return if (i == text.length - 1) content.toString() else null
            }
            content.append(ch)
            i++
        }
        return null
    }

    companion object {
        /** Dirección de carga de un .COM. */
        const val COM_ORIGIN = 0x100

        /** Hasta aquí puede crecer el programa; el resto del segmento queda para la pila (SP arranca en FFFEh). */
        const val MAX_END_OFFSET = 0xFF00

        private val DIRECTIVES = setOf(
            "ORG", "DB", "DW", "DD", "EQU", "PROC", "ENDP", "INCLUDE", "MACRO", "ENDM", "LOCK",
            "SEGMENT", "ENDS", "ASSUME", "END"
        )

        /** Atributos de SEGMENT que se aceptan y se ignoran. */
        private val SEGMENT_ATTRIBUTES = setOf("PARA", "BYTE", "WORD", "PAGE", "PUBLIC", "PRIVATE")

        private const val MAX_MACRO_DEPTH = 16
        private const val MAX_INCLUDE_DEPTH = 8

        /** Tope para el tamaño de un DUP: un poco más que lo que cabe en el segmento, para que el error sea "Program too large". */
        private const val SIZE_CAP = MAX_END_OFFSET + 1L

        private val INDIRECT_BASES = setOf("BX", "SI", "DI")

        private val LABEL_PATTERN = Regex("[A-Za-z_@][A-Za-z0-9_@]*")
        private val DUP_PATTERN = Regex("^(.+?)\\s+DUP\\s*\\((.*)\\)$", RegexOption.IGNORE_CASE)
        private val NAME_TOKEN = Regex("\\b[A-Za-z_@][A-Za-z0-9_@]*\\b")
        private val JUMP_HINT = Regex("^(SHORT|NEAR)\\s+", RegexOption.IGNORE_CASE)
        private val PTR_PREFIX = Regex("^(BYTE|WORD|DWORD)\\s+PTR\\s+", RegexOption.IGNORE_CASE)
        private val FAR_HINT = Regex("^FAR\\s+(PTR\\s+)?", RegexOption.IGNORE_CASE)
        private val ASSUME_PATTERN = Regex("^(CS|DS|ES|SS)\\s*:\\s*(\\S+)$", RegexOption.IGNORE_CASE)
        private val SEGMENT_PREFIX = Regex("^(CS|DS|ES|SS)\\s*:", RegexOption.IGNORE_CASE)
    }
}

/**
 * Lee una expresión aritmética de operando: números (10, 0Ah, 'A'),
 * símbolos, $, OFFSET nombre, paréntesis y los operadores + - * /.
 * Los símbolos quedan sin valor (se resuelven en la segunda pasada).
 */
private class ExprReader(private val text: String, private val line: Int) {

    private var pos = 0

    fun readAll(): Expr {
        val result = readSum()
        skipSpaces()
        if (pos < text.length) throw AsmException("Syntax error", line)
        return result
    }

    private fun readSum(): Expr {
        var left = readProduct()
        while (true) {
            skipSpaces()
            val operator = peek() ?: break
            if (operator != '+' && operator != '-') break
            pos++
            left = Expr.Binary(operator, left, readProduct())
        }
        return left
    }

    private fun readProduct(): Expr {
        var left = readFactor()
        while (true) {
            skipSpaces()
            val operator = peek() ?: break
            if (operator != '*' && operator != '/') break
            pos++
            left = Expr.Binary(operator, left, readFactor())
        }
        return left
    }

    private fun readFactor(): Expr {
        skipSpaces()
        val c = peek() ?: throw AsmException("Syntax error", line)
        return when {
            c == '-' -> { pos++; Expr.Negate(readFactor()) }
            c == '+' -> { pos++; readFactor() }
            c == '(' -> {
                pos++
                val inner = readSum()
                skipSpaces()
                if (peek() != ')') throw AsmException("Syntax error", line)
                pos++
                inner
            }
            c == '$' -> { pos++; Expr.Here }
            c == '\'' || c == '"' -> readCharLiteral(c)
            c.isDigit() -> readNumber()
            c.isLetter() || c == '_' || c == '@' -> readName()
            else -> throw AsmException("Syntax error", line)
        }
    }

    private fun readNumber(): Expr {
        val word = readWord().uppercase()
        // Sufijo h = hexadecimal (0Ah, 100h); sin sufijo = decimal. El 0 inicial de 0Ah es parte del número.
        val value = if (word.endsWith("H")) word.dropLast(1).toLongOrNull(16) else word.toLongOrNull()
        // Hasta 32 bits sin signo (un DD como 0FFFFFFFFh); el valor se guarda como Int con su mismo patrón de bits.
        if (value == null || value !in 0L..0xFFFFFFFFL) throw AsmException("Syntax error", line)
        return Expr.Literal(value.toInt())
    }

    private fun readName(): Expr {
        val upper = readWord().uppercase()
        if (upper == "OFFSET") {
            skipSpaces()
            val target = readWord().uppercase()
            if (target.isEmpty() || target[0].isDigit() || RegisterName.fromText(target) != null) {
                throw AsmException("Invalid operand", line)
            }
            return Expr.Symbol(target)
        }
        // Un registro dentro de una suma (BX+1) no es una expresión de constantes.
        if (RegisterName.fromText(upper) != null) throw AsmException("Invalid operand", line)
        return Expr.Symbol(upper)
    }

    private fun readCharLiteral(quote: Char): Expr {
        pos++
        val content = StringBuilder()
        while (true) {
            if (pos >= text.length) throw AsmException("Syntax error", line)
            val ch = text[pos++]
            if (ch != quote) {
                content.append(ch)
            } else if (pos < text.length && text[pos] == quote) {
                content.append(quote)
                pos++
            } else {
                break
            }
        }
        // Como número solo cabe un carácter; las cadenas largas son cosa de DB.
        if (content.length != 1 || content[0].code > 0xFF) throw AsmException("Invalid operand", line)
        return Expr.Literal(content[0].code)
    }

    private fun readWord(): String {
        val start = pos
        while (pos < text.length && (text[pos].isLetterOrDigit() || text[pos] == '_' || text[pos] == '@')) pos++
        return text.substring(start, pos)
    }

    private fun peek(): Char? = if (pos < text.length) text[pos] else null

    private fun skipSpaces() {
        while (pos < text.length && text[pos].isWhitespace()) pos++
    }
}
