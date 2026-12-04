package jp.handwriting.note.storage

import jp.handwriting.note.AppMessages
import jp.handwriting.note.R
import java.io.*

internal class ArchiveConflictException : IOException(AppMessages.text(R.string.storage_conflict))

/** Physical, immutable objects in a dedicated directory. Other files are never removed. */
internal interface PackedFiles {
    fun names(): Set<String>
    /** A positive result confirms this known name is still a direct child of this directory. */
    fun isStillListed(name: String): Boolean = false
    fun read(name: String): ByteArray
    fun openRead(name: String): InputStream = ByteArrayInputStream(read(name))
    fun writeStream(name: String, input: InputStream) = write(name, input.readBytes())
    fun digest(name: String): String = openRead(name).use(ContentHash::digest)
    fun write(name: String, bytes: ByteArray)
    fun delete(name: String)
}

