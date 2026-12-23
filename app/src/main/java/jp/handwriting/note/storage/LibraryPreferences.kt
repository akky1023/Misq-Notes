package jp.handwriting.note.storage

import jp.handwriting.note.AppMessages
import jp.handwriting.note.R

import java.io.*
import jp.handwriting.note.editor.StrokeCacheMode
import java.util.UUID

internal data class NoteFolder(val id: String, val name: String, val parent: String? = null, val color: Int = 0xFFE9B949.toInt()) {
    init { require(color ushr 24 == 255) }
}
internal enum class NoteSort(private val labelResource: Int) {
    NAME_ASC(R.string.sort_name_asc), NAME_DESC(R.string.sort_name_desc), CREATED_ASC(R.string.sort_created_asc), CREATED_DESC(R.string.sort_created_desc),
    UPDATED_ASC(R.string.sort_updated_asc), UPDATED_DESC(R.string.sort_updated_desc), MANUAL(R.string.sort_manual),
    ;
    val label get() = AppMessages.text(labelResource)
    val field get() = if (this == MANUAL) 3 else ordinal / 2
    val descending get() = this != MANUAL && ordinal % 2 == 1
    fun direction(descending: Boolean) = if (this == MANUAL) this else entries[field * 2 + if (descending) 1 else 0]
    val fieldLabel get() = listOf(AppMessages.text(R.string.sort_name), AppMessages.text(R.string.sort_created), AppMessages.text(R.string.sort_updated), AppMessages.text(R.string.sort_manual))[field]
}
internal enum class FolderSort(private val labelResource: Int) {
    NAME_ASC(R.string.sort_name_asc), NAME_DESC(R.string.sort_name_desc), MANUAL(R.string.sort_manual),
    ;
    val label get() = AppMessages.text(labelResource)
    val descending get() = this == NAME_DESC
    fun direction(descending: Boolean) = if (this == MANUAL) this else if (descending) NAME_DESC else NAME_ASC
    val fieldLabel get() = if (this == MANUAL) AppMessages.text(R.string.sort_manual) else AppMessages.text(R.string.sort_name)
}
internal const val DEFAULT_GRID_COLUMNS_PORTRAIT = 4
internal const val DEFAULT_GRID_COLUMNS_LANDSCAPE = 6
internal val GRID_COLUMNS_RANGE = 1..10

internal data class LibraryPreferences(val folders: List<NoteFolder> = emptyList(), val locations: Map<String, String> = emptyMap(),
    val grid: Boolean = true, val paper: NotePaper = NotePaper(), val suppressPenGestures: Boolean = false,
    val sorts: Map<String, NoteSort> = emptyMap(), val orders: Map<String, List<String>> = emptyMap(),
    val theme: AppThemeMode = AppThemeMode.SYSTEM, val amoled: Boolean = false,
    val strokeCache: StrokeCacheMode = StrokeCacheMode.NEARBY,
    val previewOnRight: Boolean = false, val previewWidthDp: Float = 0f, val previewHandlePosition: Float = 0.5f,
    val gridColumnsPortrait: Int = DEFAULT_GRID_COLUMNS_PORTRAIT,
    val gridColumnsLandscape: Int = DEFAULT_GRID_COLUMNS_LANDSCAPE,
    val compactGrid: Boolean = false,
    val folderSorts: Map<String, FolderSort> = emptyMap()) {
    private val foldersById: Map<String, NoteFolder>

    init {
        require(previewWidthDp.isFinite() && previewWidthDp >= 0f)
        require(previewHandlePosition.isFinite() && previewHandlePosition in 0f..1f)
        require(gridColumnsPortrait in GRID_COLUMNS_RANGE)
        require(gridColumnsLandscape in GRID_COLUMNS_RANGE)
        require(folders.size <= 10000 && locations.size <= 100000)
        foldersById = folders.associateBy { it.id }
        val ids = foldersById.keys
        require(ids.size == folders.size)
        folders.forEach { folder ->
            require(UUID.fromString(folder.id).toString() == folder.id)
            NoteFiles.validTitle(folder.name)
            require(folder.parent == null || folder.parent in ids)
        }
        val visited = HashMap<String, Int>()
        folders.forEachIndexed { index, folder ->
            var id: String? = folder.id
            while (id != null) {
                val previous = visited.putIfAbsent(id, index)
                require(previous != index)
                if (previous != null) break
                id = foldersById.getValue(id).parent
            }
        }
        locations.forEach { (note, folder) -> require(UUID.fromString(note).toString() == note && folder in ids) }
        require(sorts.size <= 10001 && orders.size <= 10001 && folderSorts.size <= 10001)
        require((sorts.keys + orders.keys + folderSorts.keys).all { it.isEmpty() || it in ids })
        require(orders.values.sumOf { it.size.toLong() } <= 100000)
        orders.forEach { (_, notes) -> require(notes.distinct().size == notes.size); notes.forEach { require(UUID.fromString(it).toString() == it) } }
    }
    fun breadcrumb(id: String?): List<NoteFolder> {
        if (id == null) return emptyList()
        val chain = ArrayList<NoteFolder>()
        var current: String? = id
        while (current != null) {
            val folder = foldersById[current] ?: break
            chain.add(folder)
            current = folder.parent
        }
        return chain.asReversed()
    }
    fun path(id: String): String = breadcrumb(id).joinToString(" / ") { it.name }
    fun folderSortFor(parent: String?) = folderSorts[parent.orEmpty()] ?: FolderSort.NAME_ASC
    fun foldersIn(parent: String?): List<NoteFolder> {
        val visible = folders.filter { it.parent == parent }
        val comparator: Comparator<NoteFolder> = when (folderSortFor(parent)) {
            FolderSort.NAME_ASC -> compareBy<NoteFolder, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.name }.thenBy { it.id }
            FolderSort.NAME_DESC -> compareBy<NoteFolder, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.name }.reversed().thenBy { it.id }
            FolderSort.MANUAL -> return visible
        }
        return visible.sortedWith(comparator)
    }
    fun added(name: String, parent: String?): LibraryPreferences = copy(folders = folders + NoteFolder(UUID.randomUUID().toString(), NoteFiles.validTitle(name), parent))
    fun reorderedFolders(parent: String?, ids: List<String>): LibraryPreferences {
        require(parent == null || parent in foldersById)
        require(ids.distinct().size == ids.size)
        val siblings = folders.filter { it.parent == parent }
        val siblingById = siblings.associateBy { it.id }
        require(ids.all { it in siblingById })
        val included = ids.toSet()
        val ordered = ids.map { siblingById.getValue(it) } + siblings.filterNot { it.id in included }
        if (ordered == siblings && folderSortFor(parent) == FolderSort.MANUAL) return this
        val iterator = ordered.iterator()
        return copy(
            folders = folders.map { if (it.parent == parent) iterator.next() else it },
            folderSorts = folderSorts + (parent.orEmpty() to FolderSort.MANUAL),
        )
    }
    fun movedFolder(id: String, newParent: String?): LibraryPreferences {
        val target = requireNotNull(foldersById[id])
        if (target.parent == newParent) return this
        require(newParent == null || newParent in foldersById)
        var cursor = newParent
        while (cursor != null) {
            require(cursor != id)
            cursor = foldersById[cursor]?.parent
        }
        return copy(folders = folders.filterNot { it.id == id } + target.copy(parent = newParent))
    }
    fun sortFor(folder: String?) = sorts[folder.orEmpty()] ?: NoteSort.UPDATED_DESC
    fun sorted(notes: List<NoteSummary>, folder: String?): List<NoteSummary> {
        val visible = notes.filter { locations[it.id] == folder }
        val comparator: Comparator<NoteSummary> = when (sortFor(folder)) {
            NoteSort.NAME_ASC -> compareBy<NoteSummary, String>(String.CASE_INSENSITIVE_ORDER) { it.title }.thenBy { it.title }
            NoteSort.NAME_DESC -> compareBy<NoteSummary, String>(String.CASE_INSENSITIVE_ORDER) { it.title }.thenBy { it.title }.reversed()
            NoteSort.CREATED_ASC -> compareBy { it.createdAt }
            NoteSort.CREATED_DESC -> compareByDescending { it.createdAt }
            NoteSort.UPDATED_ASC -> compareBy { it.updatedAt }
            NoteSort.UPDATED_DESC -> compareByDescending { it.updatedAt }
            NoteSort.MANUAL -> {
                val ranks = orders[folder.orEmpty()].orEmpty().withIndex().associate { it.value to it.index }
                compareBy<NoteSummary> { ranks[it.id] ?: Int.MAX_VALUE }.thenByDescending { it.updatedAt }
            }
        }
        return visible.sortedWith(comparator.thenBy { it.id })
    }
    fun reordered(folder: String?, notes: List<String>) = copy(sorts = sorts + (folder.orEmpty() to NoteSort.MANUAL), orders = orders + (folder.orEmpty() to notes))
    fun moved(note: String, folder: String?): LibraryPreferences {
        if (locations[note] == folder) return this
        val cleaned = orders.mapValues { (_, ids) -> ids - note }
        val key = folder.orEmpty()
        return copy(locations = locations - note + if (folder == null) emptyMap() else mapOf(note to folder),
            orders = cleaned + (key to (cleaned[key].orEmpty() + note)))
    }
    fun removedFolder(id: String): LibraryPreferences {
        require(folders.any { it.id == id })
        require(folders.none { it.parent == id } && id !in locations.values) { AppMessages.text(R.string.folder_not_empty) }
        return copy(folders = folders.filterNot { it.id == id }, sorts = sorts - id, orders = orders - id, folderSorts = folderSorts - id)
    }
}

internal class LibraryPreferencesFile(private val file: File) {
    fun read(): LibraryPreferences {
        val backup = File(file.path + ".bak")
        val settings = if (!file.exists() && !backup.exists()) LibraryPreferences()
            else try { decode(NoteFiles.readEnvelope(file)) } catch (_: Exception) { decode(NoteFiles.readEnvelope(backup)) }
        val json = File(file.parentFile, "library.json")
        return if (json.exists() || File(json.path + ".bak").exists()) LibraryJson.read(json, settings) else settings
    }
    fun write(value: LibraryPreferences) {
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        val bytes = ByteArrayOutputStream().also { b -> DataOutputStream(b).use { out ->
            out.writeInt(15); out.writeBoolean(value.grid)
            out.writeInt(value.paper.color); out.writeInt(value.paper.pattern.ordinal); out.writeInt(value.paper.lineColor); out.writeInt(value.paper.spacing)
            out.writeFloat(value.paper.lineWidth); out.writeBoolean(value.suppressPenGestures)
            out.writeInt(value.folders.size)
            value.folders.forEach { out.writeUTF(it.id); out.writeUTF(it.name); out.writeUTF(it.parent.orEmpty()); out.writeInt(it.color) }
            out.writeInt(value.locations.size); value.locations.forEach { (note, folder) -> out.writeUTF(note); out.writeUTF(folder) }
            out.writeInt(value.sorts.size); value.sorts.forEach { (folder, sort) -> out.writeUTF(folder); out.writeInt(sort.ordinal) }
            out.writeInt(value.orders.size); value.orders.forEach { (folder, notes) -> out.writeUTF(folder); out.writeInt(notes.size); notes.forEach(out::writeUTF) }
            out.writeInt(value.theme.ordinal)
            out.writeBoolean(value.amoled)
            out.writeInt(value.strokeCache.ordinal)
            value.paper.writeMargin(out)
            out.writeBoolean(false) // Reserved legacy scrollbar position, retained for format compatibility.
            out.writeBoolean(value.previewOnRight)
            out.writeFloat(value.previewWidthDp)
            out.writeFloat(value.previewHandlePosition)
            out.writeInt(value.gridColumnsPortrait)
            out.writeInt(value.gridColumnsLandscape)
            out.writeBoolean(value.compactGrid)
            out.writeInt(value.folderSorts.size); value.folderSorts.forEach { (folder, sort) -> out.writeUTF(folder); out.writeInt(sort.ordinal) }
        } }.toByteArray()
        NoteFiles.atomicWrite(file, bytes, skipUnchanged = true)
        LibraryJson.write(File(file.parentFile, "library.json"), value)
    }
    private fun decode(bytes: ByteArray): LibraryPreferences = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        try {
            val version = input.readInt(); require(version in 1..15); val grid = input.readBoolean()
            var paper = NotePaper(input.readInt(), PaperPattern.entries[input.readInt()], input.readInt(), input.readInt(), if (version >= 2) input.readFloat() else 1f)
            val suppress = version >= 2 && input.readBoolean()
            val count = input.readInt(); require(count in 0..10000)
            val folders = List(count) { NoteFolder(input.readUTF(), input.readUTF(), input.readUTF().ifEmpty { null }, if (version >= 3) input.readInt() else 0xFFE9B949.toInt()) }
            val size = input.readInt(); require(size in 0..100000)
            val pairs = List(size) { input.readUTF() to input.readUTF() }; require(pairs.map { it.first }.distinct().size == size)
            val sorts = if (version >= 3) {
                val n = input.readInt(); require(n in 0..10001)
                List(n) { input.readUTF() to NoteSort.entries[input.readInt()] }.also { require(it.map { it.first }.distinct().size == n) }.toMap()
            } else emptyMap()
            val orders = if (version >= 3) {
                val n = input.readInt(); require(n in 0..10001); var total = 0
                List(n) {
                    val folder = input.readUTF(); val count = input.readInt(); require(count in 0..100000)
                    total += count; require(total <= 100000)
                    folder to List(count) { input.readUTF() }
                }.also { require(it.map { it.first }.distinct().size == n) }.toMap()
            } else emptyMap()
            val themeId = if (version >= 4) input.readInt() else 0
            val legacyOled = version == 4 && themeId == 3
            val theme = if (legacyOled) AppThemeMode.DARK else AppThemeMode.entries[themeId]
            val amoled = if (version >= 5) input.readBoolean() else legacyOled
            if (version == 6) input.readBoolean() // Removed capture-sharing preference.
            val strokeCache = if (version >= 8) StrokeCacheMode.entries[input.readInt()] else StrokeCacheMode.NEARBY
            if (version >= 9) paper = paper.readMargin(input)
            if (version >= 10) input.readBoolean() // Removed scrollbar position.
            val previewOnRight = version >= 11 && input.readBoolean()
            val previewWidth = if (version >= 12) input.readFloat() else 0f
            val previewHandlePosition = if (version >= 12) input.readFloat() else 0.5f
            val gridColumnsPortrait = if (version >= 13) input.readInt() else DEFAULT_GRID_COLUMNS_PORTRAIT
            val gridColumnsLandscape = if (version >= 13) input.readInt() else DEFAULT_GRID_COLUMNS_LANDSCAPE
            val compactGrid = version >= 14 && input.readBoolean()
            val folderSorts = if (version >= 15) {
                val n = input.readInt(); require(n in 0..10001)
                List(n) { input.readUTF() to FolderSort.entries[input.readInt()] }.also { require(it.map { it.first }.distinct().size == n) }.toMap()
            } else emptyMap()
            require(input.available() == 0)
            LibraryPreferences(folders, pairs.toMap(), grid, paper, suppress, sorts, orders, theme, amoled, strokeCache, previewOnRight,
                previewWidth, previewHandlePosition, gridColumnsPortrait, gridColumnsLandscape, compactGrid, folderSorts)
        } catch (e: RuntimeException) { throw IOException("Invalid library settings", e) }
    }
}
