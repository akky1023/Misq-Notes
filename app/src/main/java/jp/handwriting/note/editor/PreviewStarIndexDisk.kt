package jp.handwriting.note.editor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.UUID

internal data class PreviewStarMark(
    val id: Long,
    val storageId: String,
    val bounds: StrokeIndex.Bounds,
    val kind: PreviewMarkKind = PreviewMarkKind.STAR,
)

internal enum class PreviewMarkKind { STAR, UNDERLINE }

/** Disposable per-revision index so a later open can show stars before hydrating distant ink. */
internal class PreviewStarIndexDisk(private val directory: File) {
    suspend fun read(noteId: String, revision: String): List<PreviewStarMark>? = withContext(Dispatchers.IO) {
        val file = fileFor(noteId, revision)
        if (!file.isFile || file.length() !in 1..MAX_FILE_BYTES) return@withContext null
        try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                if (input.readInt() != VERSION || input.readUTF() != noteId || input.readUTF() != revision)
                    return@withContext null
                val count = input.readInt()
                if (count !in 0..MAX_STARS) return@withContext null
                val marks = List(count) {
                    val id = input.readLong()
                    val storageId = input.readUTF()
                    val left = input.readFloat()
                    val top = input.readFloat()
                    val right = input.readFloat()
                    val bottom = input.readFloat()
                    val kind = PreviewMarkKind.values().getOrNull(input.readInt()) ?: return@withContext null
                    if (id <= 0 || storageId.length !in 1..128 ||
                        !left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite() ||
                        right < left || bottom < top) return@withContext null
                    PreviewStarMark(id, storageId, StrokeIndex.Bounds(left, top, right, bottom), kind)
                }
                if (input.read() != -1) return@withContext null
                marks
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun write(noteId: String, revision: String, marks: List<PreviewStarMark>) = withContext(Dispatchers.IO) {
        if (marks.size > MAX_STARS) return@withContext
        val file = fileFor(noteId, revision)
        val temporary = File(directory, ".preview-stars-${UUID.randomUUID()}.pending")
        try {
            if (!directory.isDirectory) directory.mkdirs()
            DataOutputStream(temporary.outputStream().buffered()).use { output ->
                output.writeInt(VERSION)
                output.writeUTF(noteId)
                output.writeUTF(revision)
                output.writeInt(marks.size)
                marks.forEach { mark ->
                    output.writeLong(mark.id)
                    output.writeUTF(mark.storageId)
                    output.writeFloat(mark.bounds.left)
                    output.writeFloat(mark.bounds.top)
                    output.writeFloat(mark.bounds.right)
                    output.writeFloat(mark.bounds.bottom)
                    output.writeInt(mark.kind.ordinal)
                }
            }
            if (temporary.length() <= MAX_FILE_BYTES)
                Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            directory.listFiles { candidate -> candidate.name.startsWith("preview-stars-") && candidate.name.endsWith(".bin") }
                ?.sortedByDescending(File::lastModified)
                ?.drop(MAX_CACHED_REVISIONS)
                ?.forEach { runCatching { it.delete() } }
        } catch (_: Exception) {
            // This index is derived data. The note remains usable when caching fails.
        } finally {
            runCatching { temporary.delete() }
        }
    }

    private fun fileFor(noteId: String, revision: String): File {
        val key = MessageDigest.getInstance("SHA-256")
            .digest("${noteId}:${revision}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(directory, "preview-stars-$key.bin")
    }

    private companion object {
        const val VERSION = 2
        const val MAX_STARS = 100_000
        const val MAX_CACHED_REVISIONS = 64
        const val MAX_FILE_BYTES = 16L * 1024 * 1024
    }
}
