package jp.handwriting.note.storage

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import jp.handwriting.note.AppMessages
import jp.handwriting.note.R
import jp.handwriting.note.editor.EditorStroke

/** One device-local clipboard shared by the notebook editors. */
internal class StrokeClipboard(directory: File) {
    private val file = File(directory, "stroke-clipboard.hwp")

    fun exists(): Boolean = file.isFile

    fun write(strokes: List<EditorStroke>) {
        require(strokes.isNotEmpty())
        val temporary = File.createTempFile("stroke-clipboard-", ".tmp", file.parentFile)
        try {
            FileOutputStream(temporary).use { stream ->
                val output = DataOutputStream(stream.buffered())
                output.writeInt(MAGIC)
                output.writeInt(strokes.size)
                var written = HEADER_BYTES.toLong()
                strokes.forEach { stroke ->
                    val record = NoteRepository.encodeStroke(stroke)
                    written += Int.SIZE_BYTES + record.size.toLong()
                    require(written <= MAX_BYTES) { AppMessages.text(R.string.stroke_clipboard_too_large) }
                    output.writeInt(record.size)
                    output.write(record)
                }
                output.flush()
                stream.fd.sync()
            }
            Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    fun read(): List<EditorStroke> = DataInputStream(file.inputStream().buffered()).use { input ->
        val fileSize = file.length()
        require(fileSize in HEADER_BYTES.toLong()..MAX_BYTES)
        require(input.readInt() == MAGIC)
        val count = input.readInt()
        var remaining = fileSize - HEADER_BYTES
        require(count in 1..(remaining / (Int.SIZE_BYTES + 1)).toInt())
        buildList {
            repeat(count) {
                val size = input.readInt()
                remaining -= Int.SIZE_BYTES
                require(size in 1..remaining.toInt())
                val record = ByteArray(size)
                input.readFully(record)
                remaining -= size
                // The temporary ID is never written into a note. Placement creates new IDs.
                add(NoteRepository.decodeStroke("", record))
            }
            require(remaining == 0L)
        }
    }

    private companion object {
        const val MAGIC = 0x484E4331
        const val HEADER_BYTES = 2 * Int.SIZE_BYTES
        const val MAX_BYTES = 64L * 1024 * 1024
    }
}
