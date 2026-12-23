package jp.handwriting.note.storage

import java.io.*

/** Document organization only. No theme, pen preferences, or app defaults are exported. */
internal object NotebookFolders {
    fun write(file: File, value: LibraryPreferences) {
        NoteFiles.atomicWrite(file, encode(value))
    }
    internal fun encode(value: LibraryPreferences): ByteArray = ByteArrayOutputStream().also { buffer -> DataOutputStream(buffer).use { out ->
            out.writeInt(2)
            out.writeInt(value.folders.size)
            value.folders.forEach { out.writeUTF(it.id); out.writeUTF(it.name); out.writeUTF(it.parent.orEmpty()); out.writeInt(it.color) }
            out.writeInt(value.locations.size); value.locations.forEach { (id, folder) -> out.writeUTF(id); out.writeUTF(folder) }
            out.writeInt(value.sorts.size); value.sorts.forEach { (folder, sort) -> out.writeUTF(folder); out.writeInt(sort.ordinal) }
            out.writeInt(value.orders.size); value.orders.forEach { (folder, ids) -> out.writeUTF(folder); out.writeInt(ids.size); ids.forEach(out::writeUTF) }
            out.writeInt(value.folderSorts.size); value.folderSorts.forEach { (folder, sort) -> out.writeUTF(folder); out.writeInt(sort.ordinal) }
        } }.toByteArray()
    fun read(file: File, settings: LibraryPreferences): LibraryPreferences = decode(NoteFiles.readEnvelope(file), settings)
    internal fun decode(bytes: ByteArray, settings: LibraryPreferences = LibraryPreferences()): LibraryPreferences = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        val version = input.readInt(); require(version in 1..2)
        fun count(max: Int): Int = input.readInt().also { require(it in 0..max) }
        val folders = List(count(10000)) { NoteFolder(input.readUTF(), input.readUTF(), input.readUTF().ifEmpty { null }, input.readInt()) }
        val locations = List(count(100000)) { input.readUTF() to input.readUTF() }
        val sorts = List(count(10001)) { input.readUTF() to NoteSort.entries[input.readInt()] }
        var total = 0
        val orders = List(count(10001)) {
            val folder = input.readUTF(); val size = count(100000); total += size; require(total <= 100000)
            folder to List(size) { input.readUTF() }
        }
        val folderSorts = if (version >= 2) List(count(10001)) { input.readUTF() to FolderSort.entries[input.readInt()] } else emptyList()
        require(input.available() == 0)
        require(listOf(locations.map { it.first }, sorts.map { it.first }, orders.map { it.first }, folderSorts.map { it.first }).all { it.size == it.distinct().size })
        settings.copy(folders = folders, locations = locations.toMap(), sorts = sorts.toMap(), orders = orders.toMap(), folderSorts = folderSorts.toMap())
    }
}
