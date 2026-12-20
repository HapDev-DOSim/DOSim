package com.keylerperales07.projectmountains.resimdos.runtime.asm

import com.keylerperales07.projectmountains.resimdos.fs.VirtualFileEntry
import com.keylerperales07.projectmountains.resimdos.fs.VirtualFileSystemException
import com.keylerperales07.projectmountains.resimdos.fs.VirtualPath
import com.keylerperales07.projectmountains.resimdos.runtime.ProcessContext
import com.keylerperales07.projectmountains.resimdos.runtime.shell.Wildcard
import java.util.Calendar

internal class FcbBlockResult(val code: Int, val records: Int)

internal class FcbService(
    private val machine: Machine,
    private val context: ProcessContext,
    val pspSegment: Int
) {
    private class Fcb(val segment: Int, val offset: Int)

    private class OpenFile(var data: ByteArray, var length: Int) {
        var dirty = false

        fun growTo(newLength: Int) {
            if (newLength > data.size) data = data.copyOf(maxOf(newLength, data.size * 2))
            if (newLength > length) length = newLength
        }

        fun resize(newLength: Int) {
            if (newLength < length) data.fill(0, newLength, length)
            growTo(newLength)
            length = newLength
        }
    }

    private class Transfer(val code: Int, val records: Int)

    private val openFiles = mutableMapOf<String, OpenFile>()

    // último nombre por FCB: con un índice, borrar entre 12h y 12h se saltaría archivos
    private val searchState = mutableMapOf<Int, String>()

    private var dtaSegment = pspSegment
    private var dtaOffset = 0x80

    private val shell get() = context.shellContext
    private val driveNumber: Int get() = shell.drive.driveLetter.uppercaseChar() - 'A' + 1

    fun setDta(segment: Int, offset: Int) {
        dtaSegment = segment
        dtaOffset = offset
    }

    fun currentDriveIndex(): Int = driveNumber - 1

    fun allocationInfo(drive: Int): Boolean {
        if (drive != 0 && drive != driveNumber) {
            machine.writeRegister(RegisterName.AL, FAILED)
            return false
        }
        machine.writeByte(pspSegment, MEDIA_BYTE_OFFSET, 0xFF)
        machine.writeRegister(RegisterName.AL, 2)
        machine.writeRegister(RegisterName.CX, 512)
        machine.writeRegister(RegisterName.DX, 320)
        machine.writeRegister(RegisterName.DS, pspSegment)
        machine.writeRegister(RegisterName.BX, MEDIA_BYTE_OFFSET)
        return true
    }

    fun flushAll() {
        for ((path, file) in openFiles) flush(path, file)
    }

    fun open(segment: Int, offset: Int): Int {
        val fcb = Fcb(segment, offset)
        if (!driveAccepted(fcb)) return FAILED
        val entry = matchingFiles(patternOf(fcb)).firstOrNull() ?: return FAILED
        val path = pathOf(entry.name) ?: return FAILED
        val file = cachedFile(path) ?: return FAILED

        writeNameFields(fcb, NAME, paddedName(entry.name))
        describeOpen(fcb, file.length, entry.modifiedAt)
        return OK
    }

    fun create(segment: Int, offset: Int): Int {
        val fcb = Fcb(segment, offset)
        val path = exactPath(fcb) ?: return FAILED
        try {
            shell.drive.writeFile(path, ByteArray(0))
        } catch (e: VirtualFileSystemException) {
            return FAILED
        }
        openFiles[path] = OpenFile(ByteArray(0), 0)
        describeOpen(fcb, 0, System.currentTimeMillis())
        return OK
    }

    fun close(segment: Int, offset: Int): Int {
        val fcb = Fcb(segment, offset)
        val path = exactPath(fcb) ?: return FAILED
        val file = openFiles[path]
        if (file != null) {
            if (!flush(path, file)) return FAILED
            openFiles.remove(path)
            return OK
        }
        return if (shell.drive.exists(path)) OK else FAILED
    }

    fun searchFirst(segment: Int, offset: Int): Int = search(Fcb(segment, offset), afterName = null)

    fun searchNext(segment: Int, offset: Int): Int {
        val last = searchState[machine.linearAddress(segment, offset)] ?: return FAILED
        return search(Fcb(segment, offset), afterName = last)
    }

    private fun search(fcb: Fcb, afterName: String?): Int {
        val key = machine.linearAddress(fcb.segment, fcb.offset)
        if (!driveAccepted(fcb)) return FAILED

        val candidates = matchingFiles(patternOf(fcb)).sortedBy { it.name.uppercase() }
        val next = if (afterName == null) {
            candidates.firstOrNull()
        } else {
            candidates.firstOrNull { it.name.uppercase() > afterName }
        }
        if (next == null) {
            searchState.remove(key)
            return FAILED
        }

        searchState[key] = next.name.uppercase()
        writeDirectoryEntry(next)
        return OK
    }

    fun delete(segment: Int, offset: Int): Int {
        val fcb = Fcb(segment, offset)
        if (!driveAccepted(fcb)) return FAILED

        var deleted = 0
        for (entry in matchingFiles(patternOf(fcb))) {
            val path = pathOf(entry.name) ?: continue
            try {
                shell.drive.deleteFile(path)
                openFiles.remove(path)
                deleted++
            } catch (e: VirtualFileSystemException) {
            }
        }
        return if (deleted > 0) OK else FAILED
    }

    fun rename(segment: Int, offset: Int): Int {
        val fcb = Fcb(segment, offset)
        if (!driveAccepted(fcb)) return FAILED

        val newPattern = joinName(nameFields(fcb, RENAME_TARGET)).uppercase()
        val plan = matchingFiles(patternOf(fcb)).map { it.name to Wildcard.apply(newPattern, it.name).uppercase() }
        if (plan.isEmpty()) return FAILED

        val taken = try {
            shell.drive.listDirectory(VirtualPath.ROOT).map { it.name.uppercase() }.toSet()
        } catch (e: VirtualFileSystemException) {
            return FAILED
        }
        val newNames = plan.map { it.second }
        if (newNames.any { it.isEmpty() || it in taken } || newNames.toSet().size != newNames.size) return FAILED

        for ((oldName, newName) in plan) {
            val path = pathOf(oldName) ?: return FAILED
            openFiles[path]?.let { flush(path, it) }
            openFiles.remove(path)
            try {
                shell.drive.rename(path, newName)
            } catch (e: VirtualFileSystemException) {
                return FAILED
            }
        }
        return OK
    }

    fun readSequential(segment: Int, offset: Int): Int {
        val fcb = Fcb(segment, offset)
        val file = fileOf(fcb) ?: return 1
        val recordSize = get16(fcb, RECORD_SIZE)
        if (recordSize == 0) return 1

        val position = currentPosition(fcb)
        val transfer = readRecords(file, recordSize, position, 1)
        if (transfer.code == 0 || transfer.code == 3) setPosition(fcb, position + 1)
        return transfer.code
    }

    fun writeSequential(segment: Int, offset: Int): Int {
        val fcb = Fcb(segment, offset)
        val file = fileOf(fcb) ?: return 1
        val recordSize = get16(fcb, RECORD_SIZE)
        if (recordSize == 0) return 1

        val position = currentPosition(fcb)
        val transfer = writeRecords(file, recordSize, position, 1)
        if (transfer.code == 0) {
            setPosition(fcb, position + 1)
            put32(fcb, FILE_SIZE, file.length)
        }
        return transfer.code
    }

    fun randomRead(segment: Int, offset: Int): Int {
        val fcb = Fcb(segment, offset)
        val file = fileOf(fcb) ?: return 1
        val recordSize = get16(fcb, RECORD_SIZE)
        if (recordSize == 0) return 1

        val record = randomRecord(fcb, recordSize)
        setPosition(fcb, record)
        return readRecords(file, recordSize, record, 1).code
    }

    fun randomWrite(segment: Int, offset: Int): Int {
        val fcb = Fcb(segment, offset)
        val file = fileOf(fcb) ?: return 1
        val recordSize = get16(fcb, RECORD_SIZE)
        if (recordSize == 0) return 1

        val record = randomRecord(fcb, recordSize)
        setPosition(fcb, record)
        val transfer = writeRecords(file, recordSize, record, 1)
        if (transfer.code == 0) put32(fcb, FILE_SIZE, file.length)
        return transfer.code
    }

    fun fileSizeInRecords(segment: Int, offset: Int): Int {
        val fcb = Fcb(segment, offset)
        val recordSize = get16(fcb, RECORD_SIZE)
        if (recordSize == 0) return FAILED
        val path = exactPath(fcb) ?: return FAILED

        val length = openFiles[path]?.length?.toLong() ?: try {
            shell.drive.getEntry(path).sizeBytes
        } catch (e: VirtualFileSystemException) {
            return FAILED
        }
        setRandomRecord(fcb, (length + recordSize - 1) / recordSize, recordSize)
        return OK
    }

    fun setRandomFromPosition(segment: Int, offset: Int) {
        val fcb = Fcb(segment, offset)
        setRandomRecord(fcb, currentPosition(fcb), get16(fcb, RECORD_SIZE))
    }

    fun randomBlockRead(segment: Int, offset: Int, count: Int): FcbBlockResult {
        val fcb = Fcb(segment, offset)
        val file = fileOf(fcb) ?: return FcbBlockResult(1, 0)
        val recordSize = get16(fcb, RECORD_SIZE)
        if (recordSize == 0) return FcbBlockResult(1, 0)

        val start = randomRecord(fcb, recordSize)
        val transfer = readRecords(file, recordSize, start, count)
        if (transfer.code != 2) moveToRecord(fcb, start + transfer.records, recordSize)
        return FcbBlockResult(transfer.code, transfer.records)
    }

    fun randomBlockWrite(segment: Int, offset: Int, count: Int): FcbBlockResult {
        val fcb = Fcb(segment, offset)
        val file = fileOf(fcb) ?: return FcbBlockResult(1, 0)
        val recordSize = get16(fcb, RECORD_SIZE)
        if (recordSize == 0) return FcbBlockResult(1, 0)

        val start = randomRecord(fcb, recordSize)
        if (count == 0) {
            val newLength = start * recordSize
            if (newLength > MAX_FILE_SIZE) return FcbBlockResult(1, 0)
            file.resize(newLength.toInt())
            file.dirty = true
            put32(fcb, FILE_SIZE, file.length)
            return FcbBlockResult(0, 0)
        }

        val transfer = writeRecords(file, recordSize, start, count)
        if (transfer.code != 2) {
            moveToRecord(fcb, start + transfer.records, recordSize)
            put32(fcb, FILE_SIZE, file.length)
        }
        return FcbBlockResult(transfer.code, transfer.records)
    }

    fun parseFilename(
        textSegment: Int,
        textOffset: Int,
        fcbSegment: Int,
        fcbOffset: Int,
        control: Int
    ): Pair<Int, Int> {
        val fcb = Fcb(fcbSegment, fcbOffset)
        fun charAt(index: Int): Int = machine.readByte(textSegment, textOffset + index)

        var p = 0
        if ((control and 0x01) != 0) {
            while (charAt(p) in LEADING_SEPARATORS) p++
        }

        if ((control and 0x02) == 0) put8(fcb, DRIVE, 0)
        if ((control and 0x04) == 0) writeNameFields(fcb, NAME, "        ")
        if ((control and 0x08) == 0) writeNameFields(fcb, EXT, "   ")

        var invalidDrive = false
        val first = charAt(p)
        if (charAt(p + 1) == ':'.code && first.toChar().isLetter()) {
            val number = first.toChar().uppercaseChar() - 'A' + 1
            if (number == driveNumber) put8(fcb, DRIVE, number) else invalidDrive = true
            p += 2
        }

        var wildcard = false

        fun readField(field: Int, width: Int) {
            var written = 0
            var filled = false
            while (true) {
                val c = charAt(p)

                if (c < 0x21 || c == '.'.code || c.toChar() in FILENAME_TERMINATORS) break
                p++
                if (filled) continue
                if (c == '*'.code) {
                    while (written < width) put8(fcb, field + written++, '?'.code)
                    wildcard = true
                    filled = true
                    continue
                }
                if (c == '?'.code) wildcard = true
                if (written < width) put8(fcb, field + written++, c.toChar().uppercaseChar().code)
            }
        }

        readField(NAME, 8)
        if (charAt(p) == '.'.code) {
            p++
            readField(EXT, 3)
        }

        val code = when {
            invalidDrive -> FAILED
            wildcard -> 1
            else -> 0
        }
        return code to p
    }

    private fun driveAccepted(fcb: Fcb): Boolean {
        val drive = get8(fcb, DRIVE)
        return drive == 0 || drive == driveNumber
    }

    private fun nameFields(fcb: Fcb, field: Int): String {
        val text = StringBuilder()
        for (i in 0 until 11) text.append(get8(fcb, field + i).toChar())
        return text.toString()
    }

    private fun writeNameFields(fcb: Fcb, field: Int, text: String) {
        for ((i, ch) in text.withIndex()) put8(fcb, field + i, ch.code and 0xFF)
    }

    private fun joinName(fields: String): String {
        val base = fields.substring(0, 8).trimEnd(' ')
        val ext = fields.substring(8, 11).trimEnd(' ')
        return if (ext.isEmpty()) base else base + "." + ext
    }

    private fun paddedName(name: String): String {
        val dot = name.lastIndexOf('.')
        val base = if (dot < 0) name else name.substring(0, dot)
        val ext = if (dot < 0) "" else name.substring(dot + 1)
        return base.padEnd(8) + ext.padEnd(3)
    }

    private fun patternOf(fcb: Fcb): String = joinName(nameFields(fcb, NAME)).uppercase()

    private fun exactPath(fcb: Fcb): String? {
        if (!driveAccepted(fcb)) return null
        val name = patternOf(fcb)
        if (name.isEmpty() || Wildcard.hasWildcard(name)) return null
        return pathOf(name)
    }

    private fun pathOf(name: String): String? = try {
        shell.resolvePath(name)
    } catch (e: VirtualFileSystemException) {
        null
    }

    private fun fitsEightDotThree(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        val base = if (dot < 0) name else name.substring(0, dot)
        val ext = if (dot < 0) "" else name.substring(dot + 1)
        return base.length in 1..8 && ext.length <= 3 && '.' !in base
    }

    private fun matchingFiles(pattern: String): List<VirtualFileEntry> = try {
        shell.drive.listDirectory(VirtualPath.ROOT)
            .filter { !it.isDirectory && fitsEightDotThree(it.name) && Wildcard.matches(pattern, it.name) }
    } catch (e: VirtualFileSystemException) {
        emptyList()
    }

    private fun writeDirectoryEntry(entry: VirtualFileEntry) {
        fun put(offset: Int, value: Int) = machine.writeByte(dtaSegment, dtaOffset + offset, value)
        fun putWord(offset: Int, value: Int) = machine.writeWord(dtaSegment, dtaOffset + offset, value)

        put(0, driveNumber)
        val entryStart = 1
        for ((i, ch) in paddedName(entry.name.uppercase()).withIndex()) put(entryStart + i, ch.code and 0xFF)
        put(entryStart + 0x0B, entry.attributes and 0x27)
        for (i in 0x0C..0x15) put(entryStart + i, 0)
        putWord(entryStart + 0x16, dosTimeOf(entry.modifiedAt))
        putWord(entryStart + 0x18, dosDateOf(entry.modifiedAt))
        putWord(entryStart + 0x1A, 2)
        putWord(entryStart + 0x1C, (entry.sizeBytes and 0xFFFF).toInt())
        putWord(entryStart + 0x1E, ((entry.sizeBytes shr 16) and 0xFFFF).toInt())
    }

    private fun cachedFile(path: String): OpenFile? {
        openFiles[path]?.let { return it }
        val bytes = try {
            shell.drive.readFile(path)
        } catch (e: VirtualFileSystemException) {
            return null
        }
        return OpenFile(bytes, bytes.size).also { openFiles[path] = it }
    }

    private fun fileOf(fcb: Fcb): OpenFile? {
        val path = exactPath(fcb) ?: return null
        return cachedFile(path)
    }

    private fun flush(path: String, file: OpenFile): Boolean {
        if (!file.dirty) return true
        return try {
            shell.drive.writeFile(path, file.data.copyOf(file.length))
            file.dirty = false
            true
        } catch (e: VirtualFileSystemException) {
            false
        }
    }

    private fun currentPosition(fcb: Fcb): Long = get16(fcb, BLOCK).toLong() * 128 + get8(fcb, CURRENT_RECORD)

    private fun setPosition(fcb: Fcb, record: Long) {
        put16(fcb, BLOCK, (record / 128).toInt())
        put8(fcb, CURRENT_RECORD, (record % 128).toInt())
    }

    private fun randomRecord(fcb: Fcb, recordSize: Int): Long {
        var value = get16(fcb, RANDOM_RECORD).toLong() or (get8(fcb, RANDOM_RECORD + 2).toLong() shl 16)
        if (recordSize < 64) value = value or (get8(fcb, RANDOM_RECORD + 3).toLong() shl 24)
        return value
    }

    private fun setRandomRecord(fcb: Fcb, record: Long, recordSize: Int) {
        put16(fcb, RANDOM_RECORD, (record and 0xFFFF).toInt())
        put8(fcb, RANDOM_RECORD + 2, ((record shr 16) and 0xFF).toInt())
        if (recordSize < 64) put8(fcb, RANDOM_RECORD + 3, ((record shr 24) and 0xFF).toInt())
    }

    private fun moveToRecord(fcb: Fcb, record: Long, recordSize: Int) {
        setPosition(fcb, record)
        setRandomRecord(fcb, record, recordSize)
    }

    private fun describeOpen(fcb: Fcb, length: Int, modifiedAt: Long) {
        put16(fcb, BLOCK, 0)
        put16(fcb, RECORD_SIZE, 128)
        put32(fcb, FILE_SIZE, length)
        put16(fcb, DATE, dosDateOf(modifiedAt))
        put16(fcb, TIME, dosTimeOf(modifiedAt))
    }

    private fun readRecords(file: OpenFile, recordSize: Int, firstRecord: Long, count: Int): Transfer {
        if (dtaOffset.toLong() + recordSize.toLong() * count > 0x10000) return Transfer(2, 0)

        var done = 0
        var partial = false
        for (i in 0 until count) {
            val position = (firstRecord + i) * recordSize
            if (position >= file.length) break

            val available = minOf((file.length - position), recordSize.toLong()).toInt()
            val target = dtaOffset + i * recordSize
            for (b in 0 until recordSize) {
                val value = if (b < available) file.data[(position + b).toInt()].toInt() and 0xFF else 0
                machine.writeByte(dtaSegment, target + b, value)
            }
            done++
            if (available < recordSize) {
                partial = true
                break
            }
        }
        val code = when {
            done == 0 -> 1
            partial -> 3
            else -> 0
        }
        return Transfer(code, done)
    }

    private fun writeRecords(file: OpenFile, recordSize: Int, firstRecord: Long, count: Int): Transfer {
        if (dtaOffset.toLong() + recordSize.toLong() * count > 0x10000) return Transfer(2, 0)

        for (i in 0 until count) {
            val position = (firstRecord + i) * recordSize
            val end = position + recordSize

            if (end > MAX_FILE_SIZE) return Transfer(1, i)

            file.growTo(end.toInt())
            val source = dtaOffset + i * recordSize
            for (b in 0 until recordSize) {
                file.data[(position + b).toInt()] = machine.readByte(dtaSegment, source + b).toByte()
            }
        }
        file.dirty = true
        return Transfer(0, count)
    }

    private fun get8(fcb: Fcb, field: Int): Int = machine.readByte(fcb.segment, fcb.offset + field)

    private fun get16(fcb: Fcb, field: Int): Int = machine.readWord(fcb.segment, fcb.offset + field)

    private fun put8(fcb: Fcb, field: Int, value: Int) = machine.writeByte(fcb.segment, fcb.offset + field, value)

    private fun put16(fcb: Fcb, field: Int, value: Int) = machine.writeWord(fcb.segment, fcb.offset + field, value)

    private fun put32(fcb: Fcb, field: Int, value: Int) {
        put16(fcb, field, value and 0xFFFF)
        put16(fcb, field + 2, (value ushr 16) and 0xFFFF)
    }

    private fun dosDateOf(millis: Long): Int {
        val c = Calendar.getInstance().apply { timeInMillis = millis }
        val year = (c.get(Calendar.YEAR) - 1980).coerceIn(0, 127)
        return (year shl 9) or ((c.get(Calendar.MONTH) + 1) shl 5) or c.get(Calendar.DAY_OF_MONTH)
    }

    private fun dosTimeOf(millis: Long): Int {
        val c = Calendar.getInstance().apply { timeInMillis = millis }
        return (c.get(Calendar.HOUR_OF_DAY) shl 11) or (c.get(Calendar.MINUTE) shl 5) or (c.get(Calendar.SECOND) / 2)
    }

    companion object {
        const val OK = 0x00
        const val FAILED = 0xFF

        private const val DRIVE = 0x00
        private const val NAME = 0x01
        private const val EXT = 0x09
        private const val BLOCK = 0x0C
        private const val RECORD_SIZE = 0x0E
        private const val FILE_SIZE = 0x10
        private const val DATE = 0x14
        private const val TIME = 0x16
        private const val RENAME_TARGET = 0x11
        private const val CURRENT_RECORD = 0x20
        private const val RANDOM_RECORD = 0x21

        private const val MEDIA_BYTE_OFFSET = 0x2C
        // tope por archivo para no agotar la memoria del teléfono
        private const val MAX_FILE_SIZE = 16L * 1024 * 1024

        private val LEADING_SEPARATORS = setOf(0x20, 0x09, ';'.code, ','.code, '='.code, '+'.code)
        private val FILENAME_TERMINATORS = setOf(':', ';', ',', '=', '+', '/', '"', '[', ']', '<', '>', '|', '\\')
    }
}