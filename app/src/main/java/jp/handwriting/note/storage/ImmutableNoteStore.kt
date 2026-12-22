package jp.handwriting.note.storage

import java.io.*
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Collections
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.Inflater
import org.json.JSONArray
import org.json.JSONObject

/** Format 3. Objects are immutable; a local head is installed only after its dependencies exist. */
internal class ImmutableNoteStore(
    val directory: File,
    internal var fetch: ((String) -> InputStream)?,
    private val syncObjectNames: (File) -> Unit,
) {
    constructor(directory: File, fetch: ((String) -> InputStream)? = null) : this(directory, fetch, ::syncNoteDirectory)

    data class Body(val objectId: String, val size: Int, val hash: String)
    data class VerifiedStroke(val ref: StrokeRef, val bytes: ByteArray, val bodyHash: String,
        val placement: StrokePlacement)
    data class Row(val ref: StrokeRef, val entity: String, val placement: StrokePlacement,
        val body: Body, val heads: List<String>, val order: Long)
    data class Tombstone(val id: Long, val entity: String, val heads: List<String>, val order: Long)
    data class Page(val key: String, val objectId: String, val count: Int, val top: Float, val bottom: Float)
    data class Root(val id: String, val info: NoteInfo, val nextId: Long, val lastOrder: Long,
        val pages: List<Page>, val history: String?, val parents: List<String>, val deleted: Boolean = false,
        val thumbnail: String? = null, val thumbnailKey: String? = null, val tombstones: Map<Long, String> = emptyMap()) {
        val count get() = if (deleted) 0 else pages.sumOf { it.count }
        val bottom get() = pages.maxOfOrNull { it.bottom } ?: 0f
    }
    data class RootDependencies(val noteId: String, val parents: List<String>, val pages: List<String>,
        val tombstones: List<String>, val history: String?, val thumbnail: String?) {
        constructor(root: Root) : this(root.info.id, root.parents, root.pages.map(Page::objectId),
            root.tombstones.values.toList(), root.history, root.thumbnail)

        internal val referenceCount get() = parents.size + pages.size + tombstones.size + 2
    }
    private val objects = File(directory, "objects").also { check(it.isDirectory || it.mkdirs()) }
    private val heads = File(directory, "heads").also { check(it.isDirectory || it.mkdirs()) }
    init { syncNoteDirectory(directory); directory.parentFile?.let(::syncNoteDirectory) }
    private class ObjectWriteBatch(var dirty: Boolean)
    private val objectWriteBatch = ThreadLocal<ObjectWriteBatch>()
    private val objectNameSyncLock = Any()
    @Volatile private var retryObjectNameSync = false

    private fun flushObjectNames() = synchronized(objectNameSyncLock) {
        retryObjectNameSync = true
        syncObjectNames(objects)
        retryObjectNameSync = false
    }

    private fun syncObjectDirectory() {
        val batch = objectWriteBatch.get()
        if (batch == null) flushObjectNames() else batch.dirty = true
    }

    /** File contents are synced individually. Publish the names together before returning. */
    fun <T> batchObjectNames(block: () -> T): T = batchObjectNames(forceSync = false, block)

    private fun <T> batchObjectNames(forceSync: Boolean, block: () -> T): T {
        if (objectWriteBatch.get() != null) {
            check(!forceSync) { "Cannot install an edit inside a batch of object writes" }
            return block()
        }
        val batch = ObjectWriteBatch(dirty = forceSync)
        objectWriteBatch.set(batch)
        return try {
            block()
        } finally {
            objectWriteBatch.remove()
            if (batch.dirty || retryObjectNameSync) flushObjectNames()
        }
    }

    fun installEdit(edit: () -> Root): Root {
        val root = batchObjectNames(forceSync = true, edit)
        writeHead(root)
        return root
    }
    private val pageCache = object : LinkedHashMap<String, List<Row>>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Row>>?) = size > 8
    }
    private data class AppendedPage(val page: Page, val rows: List<Row>)
    private val appendedPages = object : LinkedHashMap<String, AppendedPage>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AppendedPage>?) = size > 4
    }
    private data class PackRecord(val offset: Long, val payloadSize: Int, val headerIndex: Int = -1)
    private data class PackIndex(val length: Long, val records: Map<String, PackRecord>, val headers: List<ByteArray> = emptyList())
    private val packIndexes = object : LinkedHashMap<String, PackIndex>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PackIndex>?) = size > 8
    }
    private val localDependencyCache = LinkedHashMap<String, RootDependencies>(16, .75f, true)
    private var cachedDependencyReferences = 0
    private val recoveredHeads = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    fun recovered(id: String) = id in recoveredHeads
    fun hasRecoveredHead(): Boolean = recoveredHeads.any { id ->
        File(heads, id).isFile || File(heads, "$id.bak").isFile
    }
    private fun uuid(id: String) = id.also { require(UUID.fromString(it).toString() == it) }
    private fun objectFile(id: String) = File(objects, id.also { require(it.matches(OBJECT)) })
    fun objectNames(): Set<String> = objects.listFiles().orEmpty().filter { it.isFile && it.name.matches(OBJECT) }.map { it.name }.toSet()
    fun objectBytes(id: String): ByteArray = openObject(id).use { it.readBytes() }.also { verifyHash(id, it) }
    private fun verifyHash(id: String, bytes: ByteArray) {
        require(ContentHash.digest(bytes) == id.removePrefix("o-")) { "Damaged format 3 object: $id" }
    }
    fun put(bytes: ByteArray): String {
        val id = "o-${ContentHash.digest(bytes)}"; val file = objectFile(id)
        if (file.exists()) { check(objectBytes(id).contentEquals(bytes)); return id }
        writeObject(file, bytes)
        return id
    }
    private fun writeObject(file: File, bytes: ByteArray) {
        val temporary = File(objects, ".write-${UUID.randomUUID()}")
        try {
            FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
            Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE)
            syncObjectDirectory()
        } finally { temporary.delete() }
    }

    /** Torn advertisements have no effect. A matching advertisement must be a valid root. */
    fun importCommit(id: String, bytes: ByteArray): Root? {
        val file = objectFile(id)
        val hash = id.removePrefix("o-")
        if (ContentHash.digest(bytes) != hash) return null
        require(bytes.size <= MAX_METADATA_BYTES) { "Storage metadata exceeds supported size" }
        val root = decodeRoot(id, decodeMetadata(bytes, "root"))
        if (file.exists()) require(ContentHash.digest(file) == hash) { "Damaged format 3 object: $id" }
        else writeObject(file, bytes)
        rememberLocalRootDependencies(root)
        return root
    }
    fun importObject(id: String, input: InputStream, checkpoint: () -> Unit = {}) {
        val file = objectFile(id)
        if (file.exists()) { require(ContentHash.digest(file) == id.removePrefix("o-")); return }
        val temporary = File(objects, ".receive-${UUID.randomUUID()}")
        try {
            FileOutputStream(temporary).use { output ->
                val buffer = ByteArray(8192); var bytes = 0L
                while (true) { checkpoint(); val n = input.read(buffer); if (n < 0) break; bytes += n; require(bytes <= MAX_RECORD.toLong() + 8 * 1024 * 1024); output.write(buffer, 0, n) }
                output.fd.sync()
            }
            require(ContentHash.digest(temporary) == id.removePrefix("o-")) { "Damaged incoming object" }
            Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE)
            syncObjectDirectory()
        } finally { temporary.delete() }
    }
    fun openObject(id: String, checkpoint: () -> Unit = {}): InputStream {
        checkpoint()
        if (!objectFile(id).exists()) checkNotNull(fetch) { "Missing storage object: $id" }(id).use { importObject(id, it, checkpoint) }
        return objectFile(id).inputStream()
    }
    fun current(id: String): Root? {
        val file = File(heads, uuid(id)); val backup = File(file.path + ".bak")
        var failure: Exception? = null
        for (candidate in listOf(file, backup)) {
            if (!candidate.exists()) continue
            try {
                val hash = String(NoteFiles.readEnvelope(candidate), Charsets.US_ASCII)
                val root = root(hash).also { require(it.info.id == id) }
                if (candidate == backup) recoveredHeads += id else recoveredHeads.remove(id)
                return root
            } catch (error: Exception) { failure = error }
        }
        if (failure != null) throw IOException("Invalid notebook head: $id", failure)
        return null
    }
    fun ids(): Set<String> = heads.listFiles().orEmpty().filter { it.isFile }.map { it.name.removeSuffix(".bak") }
        .filter { runCatching { uuid(it) }.isSuccess }.toSet()
    fun allRoots(): List<Root> = ids().mapNotNull(::current)
    fun list(): List<Root> = allRoots().filter { !it.deleted }
    fun create(info: NoteInfo): Root = publish(Root("", info, 1, 0, emptyList(), null, emptyList()))
    fun find(root: Root, ids: Set<Long>, appending: Boolean = false): Map<Long, Row> {
        val buckets = ids.map { it / 256 }.toSet()
        return root.pages.filter { it.key.substringAfter(':').toLong() in buckets }
            .flatMap { if (appending) rowsForAppend(it) else rows(it) }.filter { it.ref.id in ids }.associateBy { it.ref.id }
    }
    fun install(root: Root, validate: Boolean = true) {
        if (validate) verify(root)
        // A concurrent receiver may have published an object name that it has yet to sync.
        flushObjectNames()
        writeHead(root)
    }
    private fun writeHead(root: Root) {
        NoteFiles.atomicWrite(File(heads, uuid(root.info.id)), root.id.toByteArray(Charsets.US_ASCII))
        syncNoteDirectory(heads)
        recoveredHeads.remove(root.info.id)
    }

    /** The journal keeps the frozen result reachable until neither local head points at a draft. */
    fun installEditSession(root: Root, openingRootId: String) {
        require(root.id == openingRootId || root.parents == listOf(openingRootId))
        val head = File(heads, uuid(root.info.id))
        fun pointsAt(file: File, id: String) =
            runCatching { String(NoteFiles.readEnvelope(file), Charsets.US_ASCII) == id }.getOrDefault(false)

        if (!pointsAt(head, root.id)) install(root, validate = false)
        val backup = File(head.path + ".bak")
        if (!pointsAt(backup, openingRootId)) {
            val staged = File(heads, ".${head.name}.session-backup")
            NoteFiles.atomicWrite(staged, openingRootId.toByteArray(Charsets.US_ASCII), skipUnchanged = true)
            Files.move(staged.toPath(), backup.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
        syncNoteDirectory(heads)
    }
    private fun json(id: String, kind: String): JSONObject {
        if (!objectFile(id).exists()) openObject(id).close()
        require(objectFile(id).length() <= MAX_METADATA_BYTES) { "Storage metadata exceeds supported size" }
        return decodeMetadata(objectBytes(id), kind)
    }
    private fun decodeMetadataJson(bytes: ByteArray): JSONObject {
        val plain = if (bytes.size >= 4 && ByteBuffer.wrap(bytes, 0, 4).int == METADATA_MAGIC) {
            decompressMetadata(bytes)
        } else bytes
        return JSONObject(String(plain, Charsets.UTF_8))
    }
    private fun decodeMetadata(bytes: ByteArray, kind: String): JSONObject =
        decodeMetadataJson(bytes).also {
            require(it.getInt("format") == 3 && it.getInt("minReader") == 3 && it.getInt("minWriter") == 3 && it.getString("kind") == kind) { "Unsupported storage format" }
        }
    private fun compressMetadata(raw: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        return try {
            val out = ByteArrayOutputStream(raw.size / 2 + 16)
            out.write((METADATA_MAGIC ushr 24) and 0xFF)
            out.write((METADATA_MAGIC ushr 16) and 0xFF)
            out.write((METADATA_MAGIC ushr 8) and 0xFF)
            out.write(METADATA_MAGIC and 0xFF)
            deflater.setInput(raw)
            deflater.finish()
            val buffer = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(buffer)
                if (n == 0 && deflater.needsInput()) break
                out.write(buffer, 0, n)
            }
            val compressed = out.toByteArray()
            if (compressed.size < raw.size) compressed else raw
        } finally {
            deflater.end()
        }
    }
    private fun decompressMetadata(bytes: ByteArray): ByteArray {
        val inflater = Inflater(true)
        return try {
            inflater.setInput(bytes, 4, bytes.size - 4)
            val out = ByteArrayOutputStream(minOf(bytes.size * 3, MAX_METADATA_BYTES))
            val buffer = ByteArray(4096)
            var total = 0
            while (!inflater.finished()) {
                val n = inflater.inflate(buffer)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) throw IOException("Truncated compressed metadata")
                    break
                }
                total += n
                require(total <= MAX_METADATA_BYTES) { "Storage metadata exceeds supported size" }
                out.write(buffer, 0, n)
            }
            if (inflater.remaining != 0) throw IOException("Trailing bytes in compressed metadata")
            out.toByteArray()
        } catch (error: java.util.zip.DataFormatException) {
            throw IOException("Damaged compressed metadata", error)
        } finally {
            inflater.end()
        }
    }
    private fun envelope(kind: String) = JSONObject().put("format", 3).put("minReader", 3).put("minWriter", 3).put("kind", kind)
    private fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        is Number -> JSONObject.numberToString(value)
        is Boolean -> value.toString()
        else -> error("Unsupported storage value")
    }
    private fun putJson(json: JSONObject): String {
        val raw = canonical(json).toByteArray(Charsets.UTF_8)
        require(raw.size <= MAX_METADATA_BYTES) { "Storage metadata exceeds supported size; previous state has been retained" }
        val threshold = if (json.optString("kind") == "root") ROOT_COMPRESS_THRESHOLD else METADATA_COMPRESS_THRESHOLD
        val bytes = if (raw.size >= threshold) compressMetadata(raw) else raw
        return put(bytes)
    }
    private fun strings(array: JSONArray) = List(array.length()) { array.getString(it) }
    private fun header(info: NoteInfo, next: Long) = java.util.Base64.getEncoder().encodeToString(NoteManifestCodec.encodeManifest(NoteManifest(info, emptyList(), next)))
    fun root(id: String): Root = decodeRoot(id, json(id, "root"))
    /** A local hint for sync. Missing objects must not trigger a remote fetch. */
    fun localRoot(id: String): Root? = verifiedLocalRootBytes(id)?.let { decodeRoot(id, decodeMetadata(it, "root")) }

    /** Reuse the decoded dependency graph after rechecking the current local bytes. */
    internal fun localRootDependencies(id: String): RootDependencies? {
        val bytes = verifiedLocalRootBytes(id) ?: return null
        synchronized(localDependencyCache) { localDependencyCache[id] }?.let { return it }
        return rememberLocalRootDependencies(decodeRoot(id, decodeMetadata(bytes, "root")))
    }

    private fun verifiedLocalRootBytes(id: String): ByteArray? {
        val file = objectFile(id)
        if (!file.isFile) return null
        val length = file.length()
        require(length in 1L..MAX_METADATA_BYTES.toLong()) { "Invalid storage metadata size" }
        val bytes = ByteArray(length.toInt())
        DataInputStream(file.inputStream()).use { input ->
            input.readFully(bytes)
            require(input.read() == -1) { "Storage metadata changed while reading" }
        }
        verifyHash(id, bytes)
        return bytes
    }

    private fun rememberLocalRootDependencies(root: Root): RootDependencies = synchronized(localDependencyCache) {
        localDependencyCache[root.id]?.let { return@synchronized it }
        val dependencies = RootDependencies(root)
        val references = dependencies.referenceCount
        if (references <= MAX_LOCAL_DEPENDENCY_REFS) {
            val eldest = localDependencyCache.entries.iterator()
            while (localDependencyCache.size >= MAX_LOCAL_DEPENDENCY_ROOTS || cachedDependencyReferences + references > MAX_LOCAL_DEPENDENCY_REFS) {
                cachedDependencyReferences -= eldest.next().value.referenceCount
                eldest.remove()
            }
            localDependencyCache[root.id] = dependencies
            cachedDependencyReferences += references
        }
        dependencies
    }
    private fun decodeRoot(id: String, json: JSONObject): Root {
        val noteId = uuid(json.getString("note"))
        val manifest = NoteManifestCodec.decodeManifest(noteId, java.util.Base64.getDecoder().decode(json.getString("header")))
        val pages = json.getJSONArray("pages").let { array -> List(array.length()) { i ->
            val p = array.getJSONObject(i)
            Page(p.getString("key"), p.getString("object"), p.getInt("count"), p.getDouble("top").toFloat(), p.getDouble("bottom").toFloat()).also {
                require(it.key.matches(PAGE_KEY) && it.objectId.matches(OBJECT) && it.count in 1..256 && it.top.isFinite() && it.bottom.isFinite() && it.bottom >= it.top)
            }
        } }
        require(pages.map { it.key }.distinct().size == pages.size && pages.sumOf { it.count.toLong() } <= 1_000_000L)
        val parents = strings(json.getJSONArray("parents")); require(parents.distinct().size == parents.size && parents.all { it.matches(OBJECT) && it != id })
        val history = json.optString("history").takeIf { it.isNotEmpty() }; require(history == null || history.matches(OBJECT))
        val tombstones = json.optJSONObject("tombstones")?.let { value -> value.keys().asSequence().associate { key ->
            key.toLong().also { require(it >= 0) } to value.getString(key).also { require(it.matches(OBJECT)) }
        } }.orEmpty()
        return Root(id, manifest.info, manifest.nextId, json.getLong("lastOrder"), pages, history, parents, json.getBoolean("deleted"),
            json.optString("thumbnail").takeIf { it.isNotEmpty() }, json.optString("thumbnailKey").takeIf { it.isNotEmpty() }, tombstones)
    }
    private fun publish(value: Root): Root {
        val parents = value.parents.distinct().sorted()
        parents.forEach { require(root(it).info.id == value.info.id) { "Invalid cross-notebook parent" } }
        val json = envelope("root").put("note", value.info.id).put("header", header(value.info, value.nextId))
            .put("lastOrder", value.lastOrder).put("parents", JSONArray(parents)).put("deleted", value.deleted)
            .put("history", value.history.orEmpty()).put("thumbnail", value.thumbnail.orEmpty()).put("thumbnailKey", value.thumbnailKey.orEmpty())
            .put("tombstones", JSONObject().also { obj -> value.tombstones.forEach { (bucket, id) -> obj.put(bucket.toString(), id) } })
            .put("pages", JSONArray().also { array -> value.pages.sortedBy { it.key }.forEach { p -> array.put(JSONObject()
                .put("key", p.key).put("object", p.objectId).put("count", p.count).put("top", p.top).put("bottom", p.bottom)) } })
        return value.copy(id = putJson(json), parents = parents)
    }
    @Synchronized fun rows(page: Page): List<Row> = pageCache[page.objectId] ?: json(page.objectId, "page").let { json ->
        require(json.getString("key") == page.key)
        val array = json.getJSONArray("rows"); require(array.length() == page.count)
        List(array.length()) { i ->
            val row = array.getJSONObject(i); val p = row.getJSONArray("placement")
            val ref = StrokeRef(row.getLong("id"), uuid(row.getString("storage")))
            val body = Body(row.getString("object"), row.getInt("size"), row.getString("hash"))
            val placement = StrokePlacement(p.getDouble(0).toFloat(), p.getDouble(1).toFloat(), p.getDouble(2).toFloat())
            require(ref.id > 0 && pageKey(ref.id, placement) == page.key && body.objectId.matches(OBJECT) && body.size in 1..MAX_RECORD && body.hash.matches(HASH))
            val versions = strings(row.getJSONArray("heads")); require(versions.isNotEmpty() && versions.distinct().size == versions.size)
            Row(ref, uuid(row.getString("entity")), placement, body, versions.map(::uuid), row.getLong("order"))
        }.also { rows ->
            require(rows.map { it.ref.id }.distinct().size == rows.size && rows.map { it.ref.storageId }.distinct().size == rows.size)
            require(rows.minOf { it.placement.top } == page.top && rows.maxOf { it.placement.bottom } == page.bottom)
            pageCache[page.objectId] = rows
        }
    }
    @Synchronized private fun rowsForAppend(page: Page): List<Row> {
        pageCache[page.objectId]?.let { return it }
        val appended = appendedPages.remove(page.objectId)?.takeIf { it.page == page } ?: return rows(page)
        // The typed rows came from the writer. Verify the persisted bytes on first use.
        require(objectFile(page.objectId).length() <= 16L * 1024 * 1024) { "Storage metadata exceeds supported size" }
        objectBytes(page.objectId)
        require(appended.rows.map { it.ref.storageId }.distinct().size == appended.rows.size)
        pageCache[page.objectId] = appended.rows
        return appended.rows
    }
    private fun page(key: String, rows: List<Row>, appending: Boolean = false): Page {
        require(rows.isNotEmpty() && rows.size <= 256)
        val ordered = rows.sortedBy { it.ref.id }
        val json = envelope("page").put("key", key).put("rows", JSONArray().also { array -> ordered.forEach { row ->
            array.put(JSONObject().put("id", row.ref.id).put("storage", row.ref.storageId).put("entity", row.entity)
                .put("placement", JSONArray().put(row.placement.startY).put(row.placement.top).put(row.placement.bottom))
                .put("object", row.body.objectId).put("size", row.body.size).put("hash", row.body.hash)
                .put("heads", JSONArray(row.heads)).put("order", row.order))
        } })
        val page = Page(key, putJson(json), rows.size, rows.minOf { it.placement.top }, rows.maxOf { it.placement.bottom })
        if (appending && ordered.none { it.placement.hasNegativeZero() }) {
            synchronized(this) { appendedPages[page.objectId] = AppendedPage(page, ordered) }
        }
        return page
    }
    // JSON writers can normalize signed zero, which needs the serialized value on re-read.
    private fun StrokePlacement.hasNegativeZero(): Boolean =
        startY.toRawBits() == Int.MIN_VALUE || top.toRawBits() == Int.MIN_VALUE || bottom.toRawBits() == Int.MIN_VALUE
    private fun pageKey(id: Long, placement: StrokePlacement) = "${placement.band}:${id / 256}"
    private fun tombstones(id: String): List<Tombstone> {
        val value = json(id, "tombstones"); val array = value.getJSONArray("rows"); require(array.length() in 1..256)
        return List(array.length()) { index ->
            val row = array.getJSONObject(index); val heads = strings(row.getJSONArray("heads")).map(::uuid)
            Tombstone(row.getLong("id"), uuid(row.getString("entity")), heads, row.getLong("order")).also {
                require(it.id > 0 && it.order > 0 && it.heads.isNotEmpty() && it.heads.distinct().size == it.heads.size)
            }
        }
    }
    private fun saveTombstones(rows: Collection<Tombstone>): String = putJson(envelope("tombstones").put("rows", JSONArray().also { array ->
        rows.sortedBy { it.id }.forEach { row -> array.put(JSONObject().put("id", row.id).put("entity", row.entity).put("heads", JSONArray(row.heads)).put("order", row.order)) }
    }))
    fun manifest(root: Root): NoteManifest = NoteManifest(root.info, object : AbstractList<StrokeRef>() {
        // Keep the manifest lazy, but locate indexed reads without scanning every preceding page.
        private val ends = IntArray(root.pages.size).also { ends ->
            var total = 0
            root.pages.forEachIndexed { index, page -> total += page.count; ends[index] = total }
        }
        override val size = if (root.deleted) 0 else ends.lastOrNull() ?: 0
        override fun get(index: Int): StrokeRef {
            require(index in 0 until size)
            val match = ends.binarySearch(index + 1)
            val page = if (match >= 0) match else -match - 1
            val start = if (page == 0) 0 else ends[page - 1]
            return rows(root.pages[page])[index - start].ref
        }
        // Sequential consumers load each page once instead of doing an indexed lookup per stroke.
        override fun iterator(): Iterator<StrokeRef> = (if (root.deleted) emptyList() else root.pages).asSequence()
            .flatMap { page -> rows(page).asSequence().map { it.ref } }.iterator()
    }, root.nextId)
    fun visible(root: Root, top: Float, bottom: Float, loaded: Set<Long>, checkpoint: () -> Unit = {}, onePage: Boolean = false): List<Pair<StrokeRef, ByteArray>> =
        readVisible(root, top, bottom, loaded, checkpoint, onePage) { row, bytes -> row.ref to bytes }

    fun verifiedVisible(root: Root, top: Float, bottom: Float, loaded: Set<Long>, checkpoint: () -> Unit, onePage: Boolean = false): List<VerifiedStroke> =
        readVisible(root, top, bottom, loaded, checkpoint, onePage) { row, bytes ->
            VerifiedStroke(row.ref, bytes, row.body.hash, row.placement)
        }

    fun planVisible(root: Root, top: Float, bottom: Float, loaded: Set<Long>, checkpoint: () -> Unit): VisibleRead =
        VisibleRead(selectVisibleRows(root, top, bottom, loaded, checkpoint, onePage = false), checkpoint)

    fun planAll(root: Root, checkpoint: () -> Unit): VisibleRead {
        if (root.deleted) return VisibleRead(emptyList(), checkpoint)
        val all = root.pages.asSequence().flatMap { page ->
            checkpoint()
            rows(page).asSequence()
        }
            .sortedBy { it.ref.id }.toList()
        return VisibleRead(all, checkpoint)
    }

    inner class VisibleRead internal constructor(selected: List<Row>, checkpoint: () -> Unit) {
        /** Selected metadata in stroke-ID order. The bodies still need to be read and verified. */
        val rows: List<Row> = Collections.unmodifiableList(selected)
        private val packs: Map<String, List<IndexedValue<Row>>>
        val packCount get() = packs.size

        init {
            val storageIds = HashSet<String>()
            packs = rows.withIndex().groupBy { (_, row) ->
                checkpoint()
                require(storageIds.add(row.ref.storageId)) { "Duplicate stroke storage ID" }
                row.body.objectId
            }
        }

        fun read(checkpoint: () -> Unit): List<VerifiedStroke> {
            val bytes = HashMap<String, ByteArray>()
            for ((objectId, members) in packs) {
                readOnePack(objectId, requestedBodies(members), bytes, checkpoint)
            }
            return rows.map { row -> VerifiedStroke(row.ref, bytes.getValue(row.ref.storageId), row.body.hash, row.placement) }
        }

        suspend fun forEachVerifiedPack(
            checkpoint: () -> Unit,
            consume: suspend (List<IndexedValue<VerifiedStroke>>) -> Unit,
        ) {
            for ((objectId, members) in packs) {
                val bytes = HashMap<String, ByteArray>()
                readOnePack(objectId, requestedBodies(members), bytes, checkpoint)
                checkpoint()
                consume(members.map { (index, row) ->
                    IndexedValue(index, VerifiedStroke(row.ref, bytes.getValue(row.ref.storageId), row.body.hash, row.placement))
                })
            }
        }

        private fun requestedBodies(members: List<IndexedValue<Row>>): Map<String, Body> =
            members.associate { (_, row) -> row.ref.storageId to row.body }
    }

    private fun <T> readVisible(
        root: Root, top: Float, bottom: Float, loaded: Set<Long>, checkpoint: () -> Unit, onePage: Boolean,
        result: (Row, ByteArray) -> T,
    ): List<T> = readVisibleRows(selectVisibleRows(root, top, bottom, loaded, checkpoint, onePage), checkpoint, result)

    private fun selectVisibleRows(
        root: Root, top: Float, bottom: Float, loaded: Set<Long>, checkpoint: () -> Unit, onePage: Boolean,
    ): List<Row> {
        if (root.deleted) return emptyList()
        val filtered = root.pages.filter { it.bottom >= top && it.top <= bottom }
        val pages = if (top.isFinite() && bottom.isFinite()) {
            val center = (top.toDouble() + bottom) / 2
            filtered.sortedBy { kotlin.math.abs((it.top.toDouble() + it.bottom) / 2 - center) }
        } else filtered.sortedBy { it.top }
        val selected = mutableListOf<Row>()
        for (page in pages) {
            checkpoint()
            val wanted = rows(page).filter { it.ref.id !in loaded && it.placement.bottom >= top && it.placement.top <= bottom }
            selected += wanted
            if (onePage && wanted.isNotEmpty()) break
        }
        selected.sortBy { it.ref.id }
        require((1 until selected.size).none { selected[it - 1].ref.id == selected[it].ref.id }) { "Duplicate visible stroke ID" }
        return selected
    }
    private fun <T> readVisibleRows(selected: List<Row>, checkpoint: () -> Unit, result: (Row, ByteArray) -> T): List<T> {
        val wanted = uniqueBodies(selected)
        val bodies = readBodies(wanted, checkpoint)
        return selected.map { result(it, bodies.getValue(it.ref.storageId)) }
    }
    fun pending(root: Root, top: Float, bottom: Float, loaded: Set<Long>) = !root.deleted && root.pages.any { page ->
        page.bottom >= top && page.top <= bottom && rows(page).any { it.ref.id !in loaded && it.placement.bottom >= top && it.placement.top <= bottom }
    }
    fun read(root: Root, refs: List<StrokeRef>): List<Pair<StrokeRef, ByteArray>> = read(root, refs) {}
    fun read(root: Root, refs: List<StrokeRef>, checkpoint: () -> Unit): List<Pair<StrokeRef, ByteArray>> =
        readSelected(root, refs, checkpoint) { row, bytes -> row.ref to bytes }

    fun verifiedRead(root: Root, refs: List<StrokeRef>, checkpoint: () -> Unit): List<VerifiedStroke> =
        readSelected(root, refs, checkpoint) { row, bytes ->
            VerifiedStroke(row.ref, bytes, row.body.hash, row.placement)
        }

    private fun <T> readSelected(root: Root, refs: List<StrokeRef>, checkpoint: () -> Unit,
        result: (Row, ByteArray) -> T): List<T> {
        val wanted = refs.associateBy { it.id }; val buckets = wanted.keys.map { it / 256 }.toSet()
        require(wanted.size == refs.size) { "Duplicate requested stroke ID" }
        val rows = root.pages.filter { it.key.substringAfter(':').toLong() in buckets }.flatMap { page ->
            checkpoint()
            rows(page)
        }
            .filter { wanted[it.ref.id] == it.ref }
        require(rows.size == refs.size) { "Missing referenced stroke" }
        val bodies = uniqueBodies(rows)
        val bytes = readBodies(bodies, checkpoint)
        val rowsById = rows.associateBy { it.ref.id }
        return refs.map { ref -> result(rowsById.getValue(ref.id), bytes.getValue(ref.storageId)) }
    }
    private fun uniqueBodies(rows: List<Row>): Map<String, Body> = rows.associate { it.ref.storageId to it.body }.also {
        require(it.size == rows.size) { "Duplicate stroke storage ID" }
    }
    private class ByteArrayKey(val bytes: ByteArray) {
        private val hash = bytes.contentHashCode()
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean = other is ByteArrayKey && bytes.contentEquals(other.bytes)
    }

    private fun inkBrushHeaderLength(bytes: ByteArray): Int {
        if (bytes.size < 28) return 0
        val buf = ByteBuffer.wrap(bytes)
        if (buf.int != INK_HEADER) return 0
        val version = buf.int
        val kind = buf.int
        if (version !in 1..7 || kind !in 1..8) return 0
        when (kind) {
            1, 2, 3 -> {}
            4 -> if (buf.remaining() < 8) return 0 else buf.position(buf.position() + 8)
            5, 6, 7, 8 -> {
                if (buf.remaining() < 8) return 0
                val type = buf.int
                buf.int // minimumPercent
                when (type) {
                    0 -> if (buf.remaining() < 4) return 0 else buf.position(buf.position() + 4)
                    1 -> if (buf.remaining() < 16) return 0 else buf.position(buf.position() + 16)
                    2, 3 -> {
                        if (buf.remaining() < 4) return 0
                        val count = buf.int
                        if (count !in 2..101) return 0
                        val needed = count * 8
                        if (buf.remaining() < needed) return 0
                        buf.position(buf.position() + needed)
                    }
                    4 -> {
                        if (buf.remaining() < 4) return 0
                        val count = buf.int
                        if (count !in 2..101) return 0
                        val needed = count * 20
                        if (buf.remaining() < needed) return 0
                        buf.position(buf.position() + needed)
                    }
                    else -> return 0
                }
            }
        }
        // color (4) + size (4) + epsilon (4)
        if (buf.remaining() <= 12) return 0
        buf.position(buf.position() + 12)
        return buf.position()
    }

    private fun pack(records: Map<String, ByteArray>): Map<String, Body> {
        val dictMap = LinkedHashMap<ByteArrayKey, Int>()
        val dict = mutableListOf<ByteArray>()
        val recordHeaders = HashMap<String, Pair<Int, Int>>(records.size)
        var savedBytes = 0L
        if (records.size >= 2) {
            for ((id, bytes) in records) {
                val headerLen = inkBrushHeaderLength(bytes)
                if (headerLen > 0) {
                    val key = ByteArrayKey(bytes.copyOf(headerLen))
                    val existing = dictMap[key]
                    val index = if (existing != null) {
                        savedBytes += headerLen - 4
                        existing
                    } else {
                        val next = dict.size
                        dictMap[key] = next
                        dict.add(key.bytes)
                        savedBytes -= 8
                        next
                    }
                    recordHeaders[id] = index to headerLen
                } else {
                    savedBytes -= 4
                }
            }
        }
        val useDictionary = dict.isNotEmpty() && savedBytes > 16L

        val temporary = File(objects, ".pack-${UUID.randomUUID()}")
        val id = try {
            FileOutputStream(temporary).use { raw -> DataOutputStream(raw).also { out ->
                if (useDictionary) {
                    out.writeInt(PACK_MAGIC_V2)
                    out.writeInt(dict.size)
                    dict.forEach { header -> out.writeInt(header.size); out.write(header) }
                    out.writeInt(records.size)
                    records.forEach { (recId, bytes) ->
                        uuid(recId); require(bytes.size in 1..MAX_RECORD)
                        val split = recordHeaders[recId]
                        out.writeUTF(recId)
                        if (split != null) {
                            val (dictIndex, headerLen) = split
                            out.writeInt(dictIndex)
                            out.writeInt(bytes.size - headerLen)
                            out.write(bytes, headerLen, bytes.size - headerLen)
                        } else {
                            out.writeInt(-1)
                            out.writeInt(bytes.size)
                            out.write(bytes)
                        }
                    }
                } else {
                    out.writeInt(PACK_MAGIC); out.writeInt(records.size)
                    records.forEach { (recId, bytes) -> uuid(recId); require(bytes.size in 1..MAX_RECORD); out.writeUTF(recId); out.writeInt(bytes.size); out.write(bytes) }
                }
                out.flush(); raw.fd.sync()
            } }
            val name = "o-${ContentHash.digest(temporary)}"; val target = objectFile(name)
            if (target.exists()) check(ContentHash.digest(target) == name.removePrefix("o-"))
            else { Files.move(temporary.toPath(), target.toPath(), ATOMIC_MOVE); syncObjectDirectory() }
            name
        } finally { temporary.delete() }
        return records.mapValues { (_, bytes) -> Body(id, bytes.size, ContentHash.digest(bytes)) }
    }
    private fun readBodies(wanted: Map<String, Body>, checkpoint: () -> Unit = {}): Map<String, ByteArray> {
        val result = mutableMapOf<String, ByteArray>()
        wanted.entries.groupBy { it.value.objectId }.forEach { (objectId, members) ->
            val requested = members.associate { it.key to it.value }
            readOnePack(objectId, requested, result, checkpoint)
        }
        return result
    }

    private fun readOnePack(objectId: String, requested: Map<String, Body>, result: MutableMap<String, ByteArray>,
        checkpoint: () -> Unit) {
        val index = synchronized(packIndexes) { packIndexes[objectId] }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val scanned = java.security.DigestInputStream(openObject(objectId, checkpoint).buffered(), digest).use { stream ->
            // The index skips repeated record parsing. Every byte, including unrequested
            // payloads and headers, still passes through the digest on every read.
            val pack = PackReader(stream, checkpoint)
            if (index != null && requested.size <= index.records.size / PACK_INDEX_SKIP_FACTOR) {
                pack.read(index, requested, result)
                null
            } else pack.scan(requested, result, cacheIndex = index == null)
        }
        require(ContentHash.hex(digest.digest()) == objectId.removePrefix("o-")) { "Damaged body pack" }
        require(requested.keys.all { it in result })
        if (scanned != null) synchronized(packIndexes) { packIndexes[objectId] = scanned }
    }

    private class PackReader(stream: InputStream, private val checkpoint: () -> Unit) {
        private var input = DataInputStream(stream)
        private val buffer by lazy(LazyThreadSafetyMode.NONE) { ByteArray(8192) }

        private fun consume(bytes: Long) {
            var remaining = bytes
            while (remaining > 0) {
                checkpoint()
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                require(n > 0)
                remaining -= n
            }
        }

        private fun body(payloadSize: Int, header: ByteArray?, ref: Body): ByteArray {
            val totalSize = (header?.size ?: 0) + payloadSize
            require(ref.size == totalSize)
            return ByteArray(totalSize).also { out ->
                val offset = if (header != null) {
                    System.arraycopy(header, 0, out, 0, header.size)
                    header.size
                } else 0
                input.readFully(out, offset, payloadSize)
                require(ContentHash.digest(out) == ref.hash)
            }
        }

        fun scan(requested: Map<String, Body>, result: MutableMap<String, ByteArray>, cacheIndex: Boolean): PackIndex? {
            var position = 0L
            val counting = object : FilterInputStream(input) {
                override fun read(): Int = super.read().also { if (it >= 0) position++ }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                    super.read(bytes, offset, length).also { if (it > 0) position += it }
            }
            if (cacheIndex) input = DataInputStream(counting)
            val magic = input.readInt()
            require(magic == PACK_MAGIC || magic == PACK_MAGIC_V2)
            val headers = if (magic == PACK_MAGIC_V2) {
                val dictCount = input.readInt()
                require(dictCount in 0..65536)
                List(dictCount) {
                    val headerSize = input.readInt()
                    require(headerSize in 1..MAX_BRUSH_HEADER_BYTES)
                    ByteArray(headerSize).also(input::readFully)
                }
            } else emptyList()
            val count = input.readInt()
            require(count in 1..1_000_000)
            val records = if (cacheIndex && count <= PACK_INDEX_MAX_RECORDS && requested.size <= count / PACK_INDEX_SKIP_FACTOR)
                HashMap<String, PackRecord>() else null
            val seen = if (records == null) HashSet<String>() else null
            repeat(count) {
                checkpoint()
                val id = input.readUTF()
                require(UUID.fromString(id).toString() == id)
                val headerIndex = if (magic == PACK_MAGIC_V2) input.readInt().also { require(it in -1 until headers.size) } else -1
                val payloadSize = input.readInt()
                require(payloadSize in 1..MAX_RECORD)
                if (records != null) require(records.put(id, PackRecord(position, payloadSize, headerIndex)) == null)
                else require(checkNotNull(seen).add(id))
                val ref = requested[id]
                if (ref != null) result[id] = body(payloadSize, if (headerIndex >= 0) headers[headerIndex] else null, ref)
                else consume(payloadSize.toLong())
            }
            require(input.read() == -1)
            return records?.let { PackIndex(position, it, headers) }
        }

        fun read(index: PackIndex, requested: Map<String, Body>, result: MutableMap<String, ByteArray>) {
            val ordered = requested.keys.map { id -> id to requireNotNull(index.records[id]) }.sortedBy { it.second.offset }
            var position = 0L
            ordered.forEach { (id, record) ->
                consume(record.offset - position)
                val header = if (record.headerIndex >= 0) index.headers[record.headerIndex] else null
                result[id] = body(record.payloadSize, header, requested.getValue(id))
                position = record.offset + record.payloadSize
            }
            consume(index.length - position)
            require(input.read() == -1)
        }
    }
    private fun eventJson(event: MisqFile.Event) = JSONObject().put("version", event.version).put("entity", event.entity)
        .put("parents", JSONArray(event.parents)).put("blob", event.blob ?: JSONObject.NULL).put("order", event.order).put("at", event.at)
    private fun event(json: JSONObject) = MisqFile.Event(uuid(json.getString("version")), uuid(json.getString("entity")),
        strings(json.getJSONArray("parents")).map(::uuid), if (json.isNull("blob")) null else uuid(json.getString("blob")), json.getLong("order"), json.getLong("at"))
    private fun history(parent: String?, events: List<MisqFile.Event>, entities: Map<Long, String>, bodies: Map<String, Body>, placements: Map<String, StrokePlacement> = emptyMap()): String {
        val eventChunks = events.chunked(256); val entityChunks = entities.entries.sortedBy { it.key }.chunked(256)
        val bodyChunks = bodies.entries.sortedBy { it.key }.chunked(256); val placementChunks = placements.entries.sortedBy { it.key }.chunked(256)
        var prior = parent
        repeat(maxOf(1, eventChunks.size, entityChunks.size, bodyChunks.size, placementChunks.size)) { part ->
            val json = envelope("history").put("parent", prior.orEmpty()).put("events", JSONArray().also { array -> eventChunks.getOrNull(part).orEmpty().forEach { array.put(eventJson(it)) } })
                .put("entities", JSONObject().also { obj -> entityChunks.getOrNull(part).orEmpty().forEach { (id, entity) -> obj.put(id.toString(), entity) } })
                .put("bodies", JSONObject().also { obj -> bodyChunks.getOrNull(part).orEmpty().forEach { (id, body) -> obj.put(id, JSONObject().put("object", body.objectId).put("size", body.size).put("hash", body.hash)) } })
                .put("placements", JSONObject().also { obj -> placementChunks.getOrNull(part).orEmpty().forEach { (id, p) -> obj.put(id, JSONArray().put(p.startY).put(p.top).put(p.bottom)) } })
            prior = putJson(json)
        }
        return checkNotNull(prior)
    }
    fun history(root: Root): Triple<List<MisqFile.Event>, Map<Long, String>, Map<String, Body>> {
        val chunks = mutableListOf<JSONObject>(); val seen = mutableSetOf<String>(); var cursor = root.history
        while (cursor != null) {
            require(seen.add(cursor))
            val json = json(cursor, "history"); chunks += json; cursor = json.optString("parent").takeIf { it.isNotEmpty() }
        }
        val events = mutableListOf<MisqFile.Event>(); val entities = mutableMapOf<Long, String>(); val bodies = mutableMapOf<String, Body>()
        chunks.asReversed().forEach { chunk ->
            val array = chunk.getJSONArray("events"); repeat(array.length()) { events += event(array.getJSONObject(it)) }
            val ids = chunk.getJSONObject("entities"); ids.keys().forEach { entities[it.toLong()] = uuid(ids.getString(it)) }
            val blobs = chunk.getJSONObject("bodies"); blobs.keys().forEach { id ->
                val body = blobs.getJSONObject(id); val value = Body(body.getString("object"), body.getInt("size"), body.getString("hash"))
                require(value.objectId.matches(OBJECT) && value.size in 1..MAX_RECORD && value.hash.matches(HASH))
                bodies.put(uuid(id), value)?.let { require(it.hash == value.hash && it.size == value.size) { "Conflicting immutable body" } }
            }
        }
        val versions = mutableMapOf<String, String>()
        events.forEach { e -> require(e.version !in versions && e.parents.all { versions[it] == e.entity } && (e.blob == null || e.blob in bodies)); versions[e.version] = e.entity }
        return Triple(events, entities, bodies)
    }
    fun importNote(source: MisqFile, parents: List<String> = emptyList(), checkpoint: () -> Unit = {}): Root {
        val index = source.index(); source.validate()
        val bodies = mutableMapOf<String, Body>(); var records = linkedMapOf<String, ByteArray>(); var size = 0L
        val entityBands = index.manifest.strokes.associate { ref -> index.entities.getValue(ref.id) to index.placements[ref.storageId]?.band }
        val historicalBands = index.events.mapNotNull { event -> event.blob?.let { it to entityBands[event.entity] } }.toMap()
        val groups = index.records.keys.groupBy { index.placements[it]?.band ?: historicalBands[it] ?: Long.MIN_VALUE }.toSortedMap()
        for (group in groups.values) {
        for (id in group.sorted()) {
            checkpoint(); val bytes = source.stroke(id)
            if (records.isNotEmpty() && size + bytes.size > PACK_TARGET) { bodies += pack(records); records = linkedMapOf(); size = 0 }
            records[id] = bytes; size += bytes.size
            if (size >= PACK_TARGET) { bodies += pack(records); records = linkedMapOf(); size = 0 }
        }
        if (records.isNotEmpty()) bodies += pack(records)
        records = linkedMapOf(); size = 0
        }
        val byEntity = index.events.groupBy { it.entity }
        val rows = index.manifest.strokes.map { ref ->
            val entity = index.entities.getValue(ref.id); val events = byEntity.getValue(entity); val p = index.placements[ref.storageId]
                ?: throw IOException("Migration requires stroke placements")
            Row(ref, entity, p, bodies.getValue(ref.storageId), MisqFile.frontier(events).map { it.version }, events.last().order)
        }
        val pages = rows.groupBy { pageKey(it.ref.id, it.placement) }.map { (key, entries) -> page(key, entries) }
        val history = history(null, index.events, index.entities, bodies, index.placements)
        val active = index.manifest.strokes.map { it.id }.toSet()
        val removed = index.entities.filterKeys { it !in active }.mapNotNull { (id, entity) ->
            val frontier = MisqFile.frontier(byEntity[entity].orEmpty())
            if (frontier.isNotEmpty() && frontier.all { it.blob == null }) Tombstone(id, entity, frontier.map { it.version }, frontier.first().order) else null
        }.groupBy { it.id / 256 }.mapValues { saveTombstones(it.value) }
        val thumb = source.thumbnail()?.let(::put)
        val root = publish(Root("", index.manifest.info, index.manifest.nextId, index.events.maxOfOrNull { it.order } ?: 0, pages, history, parents,
            thumbnail = thumb, tombstones = removed))
        verify(root); return root
    }
    /** Only observed IDs may be deleted; unread pages are retained by reference. */
    fun edit(base: Root, info: NoteInfo, nextId: Long, observed: Set<Long>, entries: List<Pair<StrokeRef, Pair<StrokePlacement, ByteArray>>>,
        addedSince: Long = Long.MAX_VALUE, appending: Boolean = false): Root {
        require(!base.deleted && info.id == base.info.id && nextId >= base.nextId)
        val incoming = entries.associateBy { it.first.id }; require(incoming.size == entries.size && entries.all { it.first.id > 0 && it.first.id < nextId })
        val touchedBuckets = (observed + incoming.keys).map { it / 256 }.toSet()
        val affected = base.pages.filter { it.key.substringAfter(':').toLong() in touchedBuckets || it.key.substringAfter(':').toLong() >= addedSince / 256 }
        val oldRows = affected.flatMap { if (appending) rowsForAppend(it) else rows(it) }.associateBy { it.ref.id }
        val retained = oldRows.toMutableMap()
        val removed = base.tombstones.filterKeys { it in touchedBuckets || it >= addedSince / 256 }
            .values.flatMap(::tombstones).associateBy { it.id }.toMutableMap()
        val tombstoneBuckets = (touchedBuckets + base.tombstones.keys.filter { it >= addedSince / 256 }).toSet()
        val events = mutableListOf<MisqFile.Event>(); val entities = mutableMapOf<Long, String>(); val newBodies = mutableMapOf<String, Body>()
        var lastOrder = base.lastOrder
        val replacements = incoming.values.filter { oldRows[it.first.id]?.ref != it.first }
        var batch = linkedMapOf<String, ByteArray>(); var bytes = 0L
        replacements.groupBy { it.second.first.band }.toSortedMap().values.forEach { group ->
        group.forEach { entry ->
            if (batch.isNotEmpty() && bytes + entry.second.second.size > PACK_TARGET) { newBodies += pack(batch); batch = linkedMapOf(); bytes = 0 }
            batch[entry.first.storageId] = entry.second.second; bytes += entry.second.second.size
        }
        if (batch.isNotEmpty()) newBodies += pack(batch)
        batch = linkedMapOf(); bytes = 0
        }
        // Keep the compatible event encoding, but omit wall-clock information from new stroke events.
        (observed + oldRows.keys.filter { it >= addedSince } + incoming.keys).forEach { id ->
            val old = oldRows[id]; val entry = incoming[id]
            if (entry == null) {
                if (old != null) {
                    retained.remove(id)
                    val version = MisqFile.Event(UUID.randomUUID().toString(), old.entity, old.heads, null, old.order)
                    events += version; removed[id] = Tombstone(id, old.entity, listOf(version.version), old.order)
                }
            } else {
                val dead = removed.remove(id)
                val entity = old?.entity ?: dead?.entity ?: entry.first.storageId; val order = old?.order ?: dead?.order ?: ++lastOrder
                val version = if (old?.ref == entry.first) null else MisqFile.Event(UUID.randomUUID().toString(), entity, old?.heads ?: dead?.heads.orEmpty(), entry.first.storageId, order)
                if (version != null) { events += version; entities[id] = entity }
                retained[id] = Row(entry.first, entity, entry.second.first, if (version == null) checkNotNull(old).body else newBodies.getValue(entry.first.storageId), version?.let { listOf(it.version) } ?: checkNotNull(old).heads, order)
            }
        }
        val unchanged = base.pages.filter { it !in affected }
        val pages = unchanged + retained.values.groupBy { pageKey(it.ref.id, it.placement) }.map { (key, rows) -> page(key, rows, appending) }
        require(pages.map { it.key }.distinct().size == pages.size)
        val history = if (events.isEmpty()) base.history else history(base.history, events, entities, newBodies, replacements.associate { it.first.storageId to it.second.first })
        val tombstones = base.tombstones.filterKeys { it !in tombstoneBuckets } + removed.values.groupBy { it.id / 256 }.mapValues { saveTombstones(it.value) }
        val updated = base.copy(id = "", info = info, nextId = nextId, lastOrder = lastOrder, pages = pages,
            history = history, parents = listOf(base.id), thumbnailKey = null, tombstones = tombstones)
        if (base.thumbnail == null || base.thumbnailKey == null || base.info.paper.color != info.paper.color) {
            return publish(updated)
        }
        val orderedPages = pages.sortedBy { it.key }
        val thumbnailKey = if (previewPages(base.pages) == previewPages(orderedPages) &&
            base.thumbnailKey == previewKey(base)) previewKey(updated.copy(pages = orderedPages)) else null
        return publish(updated.copy(thumbnailKey = thumbnailKey))
    }
    // Page identities cover both the visible rows and their immutable stroke bodies.
    private fun previewPages(pages: List<Page>) = pages.filter { it.bottom >= 0f && it.top <= PREVIEW_LIMIT }

    /** Derive the final stroke changes from page identities, without loading untouched pages or draft history. */
    fun squashEditSession(base: Root, draft: Root): Root {
        require(!base.deleted && !draft.deleted && base.info.id == draft.info.id && draft.nextId >= base.nextId)
        if (draft.id == base.id) return base
        require(base.info.createdAt == draft.info.createdAt)

        val openingPages = base.pages.associateBy(Page::key)
        val draftPages = draft.pages.associateBy(Page::key)
        val changedKeys = (openingPages.keys + draftPages.keys).filterTo(mutableSetOf()) { openingPages[it] != draftPages[it] }
        val openingRows = changedKeys.mapNotNull(openingPages::get).flatMap(::rows).associateBy { it.ref.id }
        val draftRows = changedKeys.mapNotNull(draftPages::get).flatMap(::rows).associateBy { it.ref.id }
        val deletedIds = openingRows.keys - draftRows.keys
        val addedIds = draftRows.keys - openingRows.keys
        val replacements = draftRows.values.filter { openingRows[it.ref.id]?.ref != it.ref }

        val sameHeader = draft.info.title == base.info.title && draft.info.paper == base.info.paper &&
            draft.info.color == base.info.color && draft.info.size == base.info.size
        val sameStrokes = deletedIds.isEmpty() && replacements.isEmpty() && draftRows.values.all { row ->
            val old = openingRows.getValue(row.ref.id)
            // A stroke deleted and undone within one session keeps its original ref even if re-encoding differs.
            old.placement == row.placement
        }
        if (sameHeader && sameStrokes) return base

        val tombstoneBuckets = (deletedIds + addedIds).map { it / 256 }.toSet()
        val removed = base.tombstones.filterKeys { it in tombstoneBuckets }.values
            .flatMap(::tombstones).associateBy { it.id }.toMutableMap()
        val bodies = sessionBodies(replacements)
        val events = mutableListOf<MisqFile.Event>()
        val entities = mutableMapOf<Long, String>()
        val placements = mutableMapOf<String, StrokePlacement>()
        for (id in deletedIds.sorted()) {
            val old = openingRows.getValue(id)
            val event = MisqFile.Event(UUID.randomUUID().toString(), old.entity, old.heads, null, old.order)
            events += event
            removed[id] = Tombstone(id, old.entity, listOf(event.version), old.order)
        }
        val retained = draftRows.values.sortedBy { it.ref.id }.map { row ->
            val id = row.ref.id
            val old = openingRows[id]
            if (old?.ref == row.ref) {
                // Always retain the opening immutable body when an existing ref survives (e.g. delete then undo).
                old.copy(placement = row.placement)
            } else {
                val dead = removed.remove(id)
                val entity = old?.entity ?: dead?.entity ?: row.entity
                val order = old?.order ?: dead?.order ?: row.order
                require(row.entity == entity && row.order == order)
                val event = MisqFile.Event(UUID.randomUUID().toString(), entity, old?.heads ?: dead?.heads.orEmpty(), row.ref.storageId, order)
                events += event
                entities[id] = entity
                placements[row.ref.storageId] = row.placement
                row.copy(body = bodies.getValue(row.ref.storageId), heads = listOf(event.version))
            }
        }

        val changedPages = retained.groupBy { pageKey(it.ref.id, it.placement) }.map { (key, entries) ->
            page(key, entries)
        }
        val pages = (base.pages.filter { it.key !in changedKeys } + changedPages).sortedBy(Page::key)
        val tombstoneObjects = base.tombstones.filterKeys { it !in tombstoneBuckets } +
            removed.values.groupBy { it.id / 256 }.mapValues { saveTombstones(it.value) }
        // Page IDs can change during compaction even though the preview still represents the same rows.
        val validDraftPreview = draft.thumbnail != null && draft.thumbnailKey == previewKey(draft)
        val validOpeningPreview = base.thumbnail != null && base.thumbnailKey == previewKey(base) &&
            base.info.paper.color == draft.info.paper.color && previewPages(base.pages) == previewPages(pages)
        val updated = draft.copy(id = "", pages = pages, parents = listOf(base.id), tombstones = tombstoneObjects,
            lastOrder = maxOf(base.lastOrder, retained.maxOfOrNull(Row::order) ?: 0L),
            history = if (events.isEmpty()) base.history else history(base.history, events, entities, bodies, placements),
            thumbnail = if (validDraftPreview) draft.thumbnail else base.thumbnail, thumbnailKey = null)
        return publish(if (validDraftPreview || validOpeningPreview) updated.copy(thumbnailKey = previewKey(updated)) else updated)
    }

    private fun sessionBodies(rows: List<Row>): Map<String, Body> = buildMap {
        for ((objectId, members) in rows.groupBy { it.body.objectId }) {
            val requested = uniqueBodies(members)
            val count = DataInputStream(openObject(objectId)).use { input ->
                val magic = input.readInt()
                require(magic == PACK_MAGIC || magic == PACK_MAGIC_V2)
                if (magic == PACK_MAGIC_V2) {
                    val dictCount = input.readInt()
                    require(dictCount in 0..65536)
                    repeat(dictCount) {
                        val headerSize = input.readInt()
                        require(headerSize in 1..MAX_BRUSH_HEADER_BYTES)
                        var remaining = headerSize.toLong()
                        while (remaining > 0L) {
                            val skipped = input.skip(remaining)
                            if (skipped > 0L) remaining -= skipped
                            else {
                                if (input.read() < 0) throw EOFException("Truncated stroke pack")
                                remaining--
                            }
                        }
                    }
                }
                input.readInt().also { require(it in requested.size..1_000_000) }
            }
            if (count == requested.size) {
                putAll(requested)
            } else {
                // Do not publish transient records that happen to share a pack with surviving strokes.
                val bytes = linkedMapOf<String, ByteArray>()
                readOnePack(objectId, requested, bytes, checkpoint = {})
                putAll(pack(bytes))
            }
        }
    }

    fun remove(base: Root): Root {
        if (base.deleted) return base
        val removed = edit(base, base.info, base.nextId, base.pages.flatMap(::rows).map { it.ref.id }.toSet(), emptyList())
        return publish(removed.copy(id = "", deleted = true, parents = listOf(base.id)))
    }
    fun resolve(base: Root, parents: List<String>): Root = publish(base.copy(id = "", parents = parents.distinct().sorted()))
    fun equivalent(a: Root, b: Root): Boolean = a.deleted == b.deleted && a.info.id == b.info.id && a.info.title == b.info.title &&
        a.info.createdAt == b.info.createdAt && a.info.paper == b.info.paper && a.nextId == b.nextId && a.lastOrder == b.lastOrder && a.pages == b.pages && a.history == b.history && a.tombstones == b.tombstones
    fun previewKey(root: Root) = ContentHash.digest((root.info.paper.color.toString() + root.pages.joinToString { it.objectId }).toByteArray())
    fun thumbnail(root: Root): ByteArray? = root.thumbnail?.let(::objectBytes)
    fun saveThumbnail(root: Root, bytes: ByteArray): Root = publish(root.copy(id = "", thumbnail = put(bytes), thumbnailKey = previewKey(root), parents = listOf(root.id)))
    /** Expensive verification is explicit, never part of opening a viewport. */
    fun verify(root: Root, bodies: Boolean = true) {
        val rows = root.pages.flatMap(::rows); require(rows.size == root.count || root.deleted)
        require(rows.all { it.ref.id < root.nextId } && rows.map { it.ref.id }.distinct().size == rows.size && rows.map { it.ref.storageId }.distinct().size == rows.size)
        val (events, entities, records) = history(root); val histories = events.groupBy { it.entity }
        rows.forEach { row -> require(entities[row.ref.id] == row.entity && records[row.ref.storageId] == row.body)
            val frontier = MisqFile.frontier(histories[row.entity].orEmpty()); require(frontier.map { it.version }.toSet() == row.heads.toSet() && frontier.all { it.blob == row.ref.storageId }) }
        val activeIds = rows.map { it.ref.id }.toSet()
        root.tombstones.forEach { (bucket, objectId) -> tombstones(objectId).forEach { dead ->
            require(dead.id / 256 == bucket && dead.id < root.nextId && dead.id !in activeIds && entities[dead.id] == dead.entity)
            val frontier = MisqFile.frontier(histories[dead.entity].orEmpty()); require(frontier.all { it.blob == null } && frontier.map { it.version }.toSet() == dead.heads.toSet())
        } }
        if (bodies) {
            records.entries.groupBy { it.value.objectId }.values.forEach { batch -> readBodies(batch.associate { it.toPair() }) }
            root.thumbnail?.let(::objectBytes)
        }
    }
    fun export(root: Root, target: File, checkpoint: () -> Unit = {}) {
        val manifest = manifest(root).copy(strokes = manifest(root).strokes.sortedBy { it.id })
        val (events, entities, bodies) = history(root)
        val placements = mutableMapOf<String, StrokePlacement>(); val chunks = mutableListOf<JSONObject>(); var cursor = root.history
        while (cursor != null) { val value = json(cursor, "history"); chunks += value; cursor = value.optString("parent").takeIf { it.isNotEmpty() } }
        chunks.asReversed().forEach { chunk -> chunk.optJSONObject("placements")?.let { values -> values.keys().forEach { id ->
            val p = values.getJSONArray(id); placements[id] = StrokePlacement(p.getDouble(0).toFloat(), p.getDouble(1).toFloat(), p.getDouble(2).toFloat())
        } } }
        root.pages.flatMap(::rows).forEach { placements[it.ref.storageId] = it.placement }
        val groups = bodies.entries.groupBy { it.value.objectId }
        var loadedPack: String? = null; var loaded = emptyMap<String, ByteArray>()
        val ordered = groups.values.flatMap { group -> group.map { it.key } }.toCollection(linkedSetOf())
        MisqFile(target).importSnapshot(manifest, events, entities, placements, ordered, thumbnail(root), checkpoint) { id ->
            val pack = bodies.getValue(id).objectId
            if (loadedPack != pack) { loaded = readBodies(groups.getValue(pack).associate { it.toPair() }, checkpoint); loadedPack = pack }
            loaded.getValue(id)
        }
    }
    /** Immutable dependency graph; there is deliberately no physical garbage collection. */
    fun dependencies(id: String): Set<String> {
        val file = objectFile(id)
        val header = ByteArray(4)
        val readCount = file.inputStream().use { it.read(header) }
        if (readCount <= 0) return emptySet()
        val isJson = header[0] == '{'.code.toByte()
        val isCompressed = readCount == 4 && ByteBuffer.wrap(header).int == METADATA_MAGIC
        if (!isJson && !isCompressed) return emptySet()
        val value = decodeMetadataJson(objectBytes(id))
        require(value.getInt("format") == 3 && value.getInt("minReader") == 3 && value.getInt("minWriter") == 3)
        return when (value.getString("kind")) {
            "root" -> decodeRoot(id, value).let { root -> root.pages.map { it.objectId }.toSet() + listOfNotNull(root.history, root.thumbnail) }
            "page" -> value.getJSONArray("rows").let { rows -> (0 until rows.length()).map { rows.getJSONObject(it).getString("object") }.toSet() }
            "history" -> listOfNotNull(value.optString("parent").takeIf { it.isNotEmpty() }).toSet() + value.getJSONObject("bodies").let { bodies -> bodies.keys().asSequence().map { bodies.getJSONObject(it).getString("object") }.toSet() }
            else -> error("Unknown storage object")
        }.also { require(it.all { name -> name.matches(OBJECT) }) }
    }
    fun closure(root: Root, stop: Set<String> = emptySet()): Set<String> = closure(root, stop, emptyMap())

    internal fun closureFromVerifiedRoots(root: Root, verified: Map<String, RootDependencies>): Set<String> =
        closure(root, emptySet(), verified)

    private fun closure(root: Root, stop: Set<String>, verified: Map<String, RootDependencies>): Set<String> {
        val found = linkedSetOf<String>()
        val pending = java.util.ArrayDeque<Pair<String, String>>()
        fun visit(id: String, kind: String) {
            // Record dependencies in discovery order and queue only objects that need parsing.
            if (found.add(id) && kind != "body" && id !in stop) pending.add(id to kind)
        }
        visit(root.id, "root")
        while (pending.isNotEmpty()) {
            val (id, kind) = pending.removeFirst()
            when (kind) {
                "root" -> (verified[id] ?: RootDependencies(this.root(id))).let { r ->
                    require(r.noteId == root.info.id) { "Invalid cross-notebook ancestor" }
                    r.pages.forEach { visit(it, "page") }
                    r.tombstones.forEach { visit(it, "tombstones") }
                    r.parents.forEach { visit(it, "root") }
                    r.history?.let { visit(it, "history") }; r.thumbnail?.let { visit(it, "body") }
                }
                "page" -> json(id, kind).getJSONArray("rows").let { rows -> repeat(rows.length()) { visit(rows.getJSONObject(it).getString("object"), "body") } }
                "history" -> {
                    val value = json(id, kind)
                    value.optString("parent").takeIf { it.isNotEmpty() }?.let { visit(it, "history") }
                    value.getJSONObject("bodies").let { records -> records.keys().forEach { visit(records.getJSONObject(it).getString("object"), "body") } }
                }
                else -> json(id, kind)
            }
        }
        return found
    }
    companion object {
        internal const val PREVIEW_LIMIT = 1000f
        private const val PACK_MAGIC = 0x4D535033
        private const val PACK_MAGIC_V2 = 0x4D535034
        private const val METADATA_MAGIC = 0x4D534A5A // MSJZ
        private const val METADATA_COMPRESS_THRESHOLD = 512
        private const val ROOT_COMPRESS_THRESHOLD = 2048
        private const val INK_HEADER = 0x484E5331 // HNS1
        private const val MAX_BRUSH_HEADER_BYTES = 64 * 1024
        private const val PACK_INDEX_MAX_RECORDS = 4096
        private const val PACK_INDEX_SKIP_FACTOR = 4
        private const val MAX_RECORD = 128 * 1024 * 1024
        private const val MAX_METADATA_BYTES = 16 * 1024 * 1024
        private const val MAX_LOCAL_DEPENDENCY_ROOTS = 1024
        private const val MAX_LOCAL_DEPENDENCY_REFS = 32 * 1024
        private const val PACK_TARGET = 4L * 1024 * 1024
        private val HASH = Regex("[a-f0-9]{64}")
        internal val OBJECT = Regex("o-[a-f0-9]{64}")
        private val PAGE_KEY = Regex("-?[0-9]+:[0-9]+")
    }
}
