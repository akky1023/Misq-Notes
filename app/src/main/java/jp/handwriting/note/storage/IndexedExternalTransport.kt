package jp.handwriting.note.storage

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Sharded, compressed Format 3 external transport (`misq-v4`).
 *
 * Layout:
 * - `notes/<noteId>/commit-<rootHash>-<uuid>`: self-verifying commit receipt with embedded root metadata and pack refs.
 * - `packs/<packHash[0..1]>/pack-<packHash>-<uuid>`: deflate-compressed IndexedDeltaPack bundles (never bulk-listed).
 */
internal class IndexedExternalTransport(
    private val store: ImmutableNoteStore,
    private val root: RemoteDirectory,
    private val stagingDirectory: File = File(store.directory, ".sync-staging"),
    private val compactPackThreshold: Int = DEFAULT_COMPACT_PACK_THRESHOLD,
) {
    internal data class PackRef(val name: String, val address: IndexedDeltaPack.Address)
    internal data class Receipt(
        val fileName: String,
        val rootId: String,
        val rootBytes: ByteArray,
        val packs: List<PackRef>,
    )

    private val syncLock = ReentrantLock()
    private val notesDir = root.directory("notes")
    private val packsDir = root.directory("packs")

    // Objects confirmed to exist in a verified remote pack during this session.
    private val acknowledged = ConcurrentHashMap.newKeySet<String>()
    // Object ID -> remote PackRef for O(1) lazy fetches without listing packs/.
    private val objectLocation = ConcurrentHashMap<String, PackRef>()
    // Cached pack indexes keyed by pack file name.
    private val packIndexes = ConcurrentHashMap<String, IndexedDeltaPack.Index>()
    // Latest known remote state per note to avoid redundant directory listings and uploads.
    private val noteReceipts = ConcurrentHashMap<String, MutableMap<String, Receipt>>()
    private val notePublishedRoot = ConcurrentHashMap<String, String>()
    private val noteActivePacks = ConcurrentHashMap<String, LinkedHashMap<String, PackRef>>()
    private val noteListingLoaded = ConcurrentHashMap.newKeySet<String>()
    private val snapshotActive = ThreadLocal<Boolean>()

    init {
        store.fetch = ::openLogical
    }

    fun <T> withInventorySnapshot(block: () -> T): T = syncLock.withLock {
        if (snapshotActive.get() == true) return block()
        snapshotActive.set(true)
        try {
            block()
        } finally {
            snapshotActive.remove()
        }
    }

    fun publishAll(roots: List<ImmutableNoteStore.Root>) = syncLock.withLock {
        roots.forEach { publish(it) }
    }

    fun publish(root: ImmutableNoteStore.Root, checkpoint: () -> Unit = {}) {
        syncLock.withLock {
        val noteId = root.info.id
        if (notePublishedRoot[noteId] == root.id) return

        // On first touch of a note in this process, inspect its small per-note folder once
        // so restarts reuse already-published packs instead of re-uploading everything.
        if (noteListingLoaded.add(noteId)) {
            loadNoteReceipts(noteId)
        }
        val existingReceipts = noteReceipts[noteId].orEmpty()
        val alreadyPublished = existingReceipts.values.firstOrNull { it.rootId == root.id }
        if (alreadyPublished != null && hasAllPacks(alreadyPublished)) {
            notePublishedRoot[noteId] = root.id
            rememberActivePacks(noteId, alreadyPublished.packs)
            return
        }

        val activePacks = noteActivePacks.computeIfAbsent(noteId) { LinkedHashMap() }
        // Hydrate acknowledged objects from the note's existing remote packs if needed.
        for (pack in activePacks.values) {
            checkpoint()
            val index = packIndexes[pack.name] ?: runCatching { readPackIndex(pack) }.getOrNull()
            if (index != null) {
                packIndexes[pack.name] = index
                index.entries.forEach { entry ->
                    objectLocation.putIfAbsent(entry.id, pack)
                    acknowledged.add(entry.id)
                }
            }
        }

        val closure = store.closure(root, acknowledged)
        val missing = closure.filter { it !in acknowledged }
        val shouldCompact = compactPackThreshold > 0 && activePacks.size >= compactPackThreshold
        val allPacks: List<PackRef> = if (shouldCompact) {
            val live = store.closure(root)
            val entries = live.map { id ->
                val size = Math.toIntExact(File(store.directory, "objects/$id").length())
                IndexedDeltaPack.Entry(id, size)
            }.sortedBy(IndexedDeltaPack.Entry::id)
            val compacted = LinkedHashMap<String, PackRef>()
            var previousAddress: IndexedDeltaPack.Address? = null
            for (batch in chunkEntries(entries)) {
                checkpoint()
                val uploaded = uploadPack(batch, previous = previousAddress, checkpoint)
                previousAddress = uploaded.first.address
                packIndexes[uploaded.first.name] = uploaded.second
                for (entry in uploaded.second.entries) {
                    objectLocation[entry.id] = uploaded.first
                    acknowledged.add(entry.id)
                }
                compacted[uploaded.first.name] = uploaded.first
            }
            activePacks.clear()
            activePacks.putAll(compacted)
            compacted.values.toList()
        } else {
            if (missing.isNotEmpty()) {
                val entries = missing.map { id ->
                    val size = Math.toIntExact(File(store.directory, "objects/$id").length())
                    IndexedDeltaPack.Entry(id, size)
                }.sortedBy(IndexedDeltaPack.Entry::id)
                for (batch in chunkEntries(entries)) {
                    checkpoint()
                    val uploaded = uploadPack(batch, previous = activePacks.values.lastOrNull()?.address, checkpoint)
                    packIndexes[uploaded.first.name] = uploaded.second
                    for (entry in uploaded.second.entries) {
                        objectLocation[entry.id] = uploaded.first
                        acknowledged.add(entry.id)
                    }
                    activePacks[uploaded.first.name] = uploaded.first
                }
            }
            activePacks.values.toList()
        }

        val rootBytes = store.objectBytes(root.id)
        val receiptBytes = encodeReceipt(root.id, rootBytes, allPacks)
        val receiptName = "commit-${root.id.removePrefix("o-")}-${UUID.randomUUID()}"
        val noteFiles = notesDir.directory(noteId).files()
        noteFiles.write(receiptName, receiptBytes)
        val verified = noteFiles.read(receiptName)
        check(verified.contentEquals(receiptBytes)) { "External commit verification failed" }

        val receipt = Receipt(receiptName, root.id, rootBytes, allPacks)
        noteReceipts.computeIfAbsent(noteId) { ConcurrentHashMap() }[receiptName] = receipt
        notePublishedRoot[noteId] = root.id
        acknowledged.addAll(closure)
        }
    }

    /**
     * Safely removes obsolete ancestor receipts and unreferenced packs without ever listing `packs/`.
     * Divergent notes (multiple heads) are never pruned.
     */
    fun pruneObsolete() = syncLock.withLock {
        val allNoteIds = noteIds()
        val candidateObsoletePacks = LinkedHashMap<String, PackRef>()
        val keptPacks = HashSet<String>()

        for (noteId in allNoteIds) {
            loadNoteReceipts(noteId)
            val receipts = noteReceipts[noteId].orEmpty()
            if (receipts.isEmpty()) continue
            if (receipts.size == 1) {
                receipts.values.single().packs.forEach { keptPacks.add(it.name) }
                continue
            }

            val tipHeads = runCatching { heads(noteId) }.getOrNull()
            if (tipHeads == null || tipHeads.size != 1) {
                receipts.values.forEach { r -> r.packs.forEach { keptPacks.add(it.name) } }
                continue
            }
            val headId = tipHeads.single().id
            val headReceipts = receipts.values.filter { it.rootId == headId }
            val keeper = headReceipts.firstOrNull { hasAllPacks(it) }
            if (keeper == null) {
                receipts.values.forEach { r -> r.packs.forEach { keptPacks.add(it.name) } }
                continue
            }

            keeper.packs.forEach { keptPacks.add(it.name) }
            val noteFiles = notesDir.directory(noteId).files()
            val cached = noteReceipts[noteId]
            for (obsolete in receipts.values) {
                if (obsolete.fileName == keeper.fileName) continue
                runCatching {
                    noteFiles.delete(obsolete.fileName)
                    cached?.remove(obsolete.fileName)
                    obsolete.packs.forEach { candidateObsoletePacks.putIfAbsent(it.name, it) }
                }
            }
            noteActivePacks[noteId] = LinkedHashMap<String, PackRef>().apply {
                keeper.packs.forEach { put(it.name, it) }
            }
        }

        for ((packName, packRef) in candidateObsoletePacks) {
            if (packName in keptPacks) continue
            runCatching {
                packShard(packRef).delete(packName)
                val removedIndex = packIndexes.remove(packName)
                removedIndex?.entries?.forEach { entry ->
                    if (objectLocation[entry.id]?.name == packName) {
                        objectLocation.remove(entry.id)
                        acknowledged.remove(entry.id)
                    }
                }
            }
        }
    }

    fun noteIds(): Set<String> = syncLock.withLock {
        notesDir.childDirectories().filter { runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) }.toSet()
    }

    fun heads(noteId: String): List<ImmutableNoteStore.Root> = syncLock.withLock {
        store.batchObjectNames {
            loadNoteReceipts(noteId)
            val receipts = noteReceipts[noteId].orEmpty()
            if (receipts.isEmpty()) return@batchObjectNames emptyList()

            val byRootId = LinkedHashMap<String, MutableList<Receipt>>()
            for (receipt in receipts.values) {
                byRootId.getOrPut(receipt.rootId) { mutableListOf() }.add(receipt)
            }

            val parents = mutableMapOf<String, List<String>?>()
            val verified = mutableMapOf<String, ImmutableNoteStore.RootDependencies>()
            val imported = mutableMapOf<String, ImmutableNoteStore.Root>()
            var remainingRefs = MAX_RETAINED_DEPENDENCY_REFS

            fun remember(id: String, dependencies: ImmutableNoteStore.RootDependencies) {
                parents[id] = dependencies.parents
                if (verified.size < MAX_RETAINED_ROOTS && dependencies.referenceCount <= remainingRefs && id !in verified) {
                    verified[id] = dependencies
                    remainingRefs -= dependencies.referenceCount
                }
            }

            fun localParents(id: String): List<String>? {
                if (id in parents) return parents[id]
                val dependencies = try { store.localRootDependencies(id) } catch (_: Exception) { null }
                if (dependencies != null) remember(id, dependencies) else parents[id] = null
                return dependencies?.parents
            }

            for ((rootId, candidates) in byRootId) {
                val root = candidates.firstNotNullOfOrNull { receipt ->
                    runCatching { store.importCommit(rootId, receipt.rootBytes) }.getOrNull()
                } ?: continue
                imported[rootId] = root
                remember(rootId, ImmutableNoteStore.RootDependencies(root))
            }

            val ancestors = mutableSetOf<String>()
            val found = mutableListOf<ImmutableNoteStore.Root>()
            val pending = java.util.ArrayDeque<String>()
            for (rootId in newestFirst(imported.keys, ::localParents)) {
                if (rootId in ancestors) continue
                val root = imported[rootId] ?: continue
                found.add(root)
                root.parents.forEach(pending::add)
                while (pending.isNotEmpty()) {
                    val ancestor = pending.removeFirst()
                    if (ancestors.add(ancestor)) {
                        val links = localParents(ancestor)
                            ?: imported[ancestor]?.parents
                            ?: runCatching { store.root(ancestor).also { remember(it.id, ImmutableNoteStore.RootDependencies(it)) }.parents }.getOrNull()
                            ?: emptyList()
                        links.forEach(pending::add)
                    }
                }
            }

            val tipHeads = found.filter { it.id !in ancestors }
            for (head in tipHeads) {
                val receiptsForHead = byRootId[head.id].orEmpty()
                val usableReceipt = receiptsForHead.firstOrNull { receipt ->
                    if (!indexPacksForReceipt(receipt)) return@firstOrNull false
                    val closure = store.closureFromVerifiedRoots(head, verified)
                    closure.all { id -> File(store.directory, "objects/$id").isFile || objectLocation.containsKey(id) }
                } ?: throw IOException("Incomplete incoming state; previous state has been retained")
                rememberActivePacks(noteId, usableReceipt.packs)
                store.verify(head, bodies = false)
            }
            if (tipHeads.size == 1) {
                notePublishedRoot[noteId] = tipHeads.single().id
            }
            tipHeads
        }
    }

    private fun loadNoteReceipts(noteId: String) {
        val noteFiles = notesDir.directory(noteId).files()
        val names = noteFiles.names().filter { it.matches(COMMIT_RECEIPT) }.toSet()
        val cached = noteReceipts.computeIfAbsent(noteId) { ConcurrentHashMap() }
        cached.keys.retainAll(names)
        for (name in names) {
            if (cached.containsKey(name)) continue
            val bytes = runCatching { noteFiles.read(name) }.getOrNull() ?: continue
            val receipt = runCatching { decodeReceipt(name, bytes) }.getOrNull() ?: continue
            if ("o-${name.substring(7, 71)}" != receipt.rootId) continue
            cached[name] = receipt
        }
        // Seed active packs from the loaded receipts so publish reuses them.
        cached.values.forEach { rememberActivePacks(noteId, it.packs) }
        noteListingLoaded.add(noteId)
    }

    private fun rememberActivePacks(noteId: String, packs: List<PackRef>) {
        val map = noteActivePacks.computeIfAbsent(noteId) { LinkedHashMap() }
        for (pack in packs) {
            map.putIfAbsent(pack.name, pack)
        }
    }

    private fun hasAllPacks(receipt: Receipt): Boolean = receipt.packs.all { pack ->
        packIndexes.containsKey(pack.name) || runCatching { readPackIndex(pack) }.isSuccess
    }

    private fun indexPacksForReceipt(receipt: Receipt): Boolean {
        for (pack in receipt.packs) {
            val index = packIndexes[pack.name] ?: runCatching { readPackIndex(pack) }.getOrNull() ?: return false
            packIndexes[pack.name] = index
            for (entry in index.entries) {
                objectLocation[entry.id] = pack
                acknowledged.add(entry.id)
            }
        }
        return true
    }

    private fun packShard(pack: PackRef): PackedFiles =
        packsDir.directory(pack.address.digest.substring(0, 2)).files()

    private fun readPackIndex(pack: PackRef): IndexedDeltaPack.Index =
        packShard(pack).openRead(pack.name).use { input ->
            IndexedDeltaPack.readIndex(input, pack.address.indexDigest)
        }

    private fun uploadPack(
        entries: List<IndexedDeltaPack.Entry>,
        previous: IndexedDeltaPack.Address?,
        checkpoint: () -> Unit,
    ): Pair<PackRef, IndexedDeltaPack.Index> {
        check(stagingDirectory.isDirectory || stagingDirectory.mkdirs())
        val staged = File(stagingDirectory, "pack-${UUID.randomUUID()}.staged")
        try {
            val written = FileOutputStream(staged).buffered().use { output ->
                IndexedDeltaPack.write(
                    output = output,
                    index = IndexedDeltaPack.Index(previous, entries),
                    open = { store.openObject(it.id, checkpoint) },
                    checkpoint = checkpoint,
                    compressed = true,
                )
            }
            val packName = "pack-${written.address.digest}-${UUID.randomUUID()}"
            val packRef = PackRef(packName, written.address)
            val shard = packShard(packRef)
            staged.inputStream().buffered().use { input ->
                shard.writeStream(packName, input)
            }
            check(shard.digest(packName) == written.address.digest) { "External pack verification failed" }
            return packRef to written.index
        } finally {
            staged.delete()
        }
    }

    private fun openLogical(id: String): InputStream {
        val pack = objectLocation[id]
            ?: throw IOException("Uncommitted or missing external object: $id")
        val raw = packShard(pack).openRead(pack.name)
        // Defer pack extraction until the caller's first read() so cancellation checkpoints
        // in ImmutableNoteStore.importObject can abort before writing any local object.
        return object : InputStream() {
            private var delegate: InputStream? = null
            private var stagedFile: File? = null

            private fun ensureOpened(): InputStream {
                delegate?.let { return it }
                check(stagingDirectory.isDirectory || stagingDirectory.mkdirs())
                val temp = File(stagingDirectory, "extract-${UUID.randomUUID()}.tmp")
                stagedFile = temp
                var found = false
                try {
                    raw.buffered().use { input ->
                        IndexedDeltaPack.read(input, pack.address, stagingOutput = { entry ->
                            if (entry.id != id) null
                            else {
                                found = true
                                FileOutputStream(temp).buffered()
                            }
                        })
                    }
                    if (!found) throw IOException("Missing object in verified external pack: $id")
                    return temp.inputStream().buffered().also { delegate = it }
                } catch (error: Throwable) {
                    temp.delete()
                    throw error
                }
            }

            override fun read(): Int = ensureOpened().read()

            override fun read(b: ByteArray, off: Int, len: Int): Int = ensureOpened().read(b, off, len)

            override fun close() {
                try {
                    delegate?.close() ?: raw.close()
                } finally {
                    stagedFile?.delete()
                }
            }
        }
    }

    private fun chunkEntries(entries: List<IndexedDeltaPack.Entry>): List<List<IndexedDeltaPack.Entry>> {
        val batches = mutableListOf<List<IndexedDeltaPack.Entry>>()
        var current = mutableListOf<IndexedDeltaPack.Entry>()
        var bytes = 0L
        for (entry in entries) {
            if (current.isNotEmpty() && (current.size >= MAX_PACK_ENTRIES || bytes + entry.size > MAX_PACK_BYTES)) {
                batches.add(current)
                current = mutableListOf()
                bytes = 0L
            }
            current.add(entry)
            bytes += entry.size
        }
        if (current.isNotEmpty()) batches.add(current)
        return batches
    }

    private fun newestFirst(candidates: Set<String>, parents: (String) -> List<String>?): List<String> {
        val visited = mutableSetOf<String>()
        val oldestFirst = mutableListOf<String>()
        val pending = java.util.ArrayDeque<Pair<String, Boolean>>()
        for (candidate in candidates) {
            pending.addLast(candidate to false)
            while (pending.isNotEmpty()) {
                val (id, leaving) = pending.removeLast()
                if (leaving) {
                    if (id in candidates) oldestFirst.add(id)
                } else if (visited.add(id)) {
                    pending.addLast(id to true)
                    parents(id)?.forEach { pending.addLast(it to false) }
                }
            }
        }
        return oldestFirst.asReversed()
    }

    companion object {
        internal const val DIRECTORY_NAME = "misq-v4"
        private const val DEFAULT_COMPACT_PACK_THRESHOLD = 8
        private const val RECEIPT_MAGIC = 0x4D535234 // MSR4
        private const val RECEIPT_VERSION = 1
        private const val DIGEST_BYTES = 32
        private const val MAX_PACK_ENTRIES = 2048
        private const val MAX_PACK_BYTES = 64L * 1024 * 1024
        private const val MAX_RETAINED_ROOTS = 1024
        private const val MAX_RETAINED_DEPENDENCY_REFS = 32 * 1024
        private val COMMIT_RECEIPT = Regex("commit-[a-f0-9]{64}-[a-f0-9-]{36}")
        private val PACK_NAME = Regex("pack-[a-f0-9]{64}-[a-f0-9-]{36}")

        internal fun encodeReceipt(rootId: String, rootBytes: ByteArray, packs: List<PackRef>): ByteArray {
            val buffer = ByteArrayOutputStream()
            val digest = MessageDigest.getInstance("SHA-256")
            val data = DataOutputStream(DigestOutputStream(buffer, digest))
            data.writeInt(RECEIPT_MAGIC)
            data.writeByte(RECEIPT_VERSION)
            data.write(decodeHex(rootId.removePrefix("o-")))
            data.writeInt(rootBytes.size)
            data.write(rootBytes)
            data.writeInt(packs.size)
            for (pack in packs) {
                require(pack.name.matches(PACK_NAME))
                val nameBytes = pack.name.toByteArray(Charsets.UTF_8)
                data.write(decodeHex(pack.address.digest))
                data.write(decodeHex(pack.address.indexDigest))
                data.writeShort(nameBytes.size)
                data.write(nameBytes)
            }
            data.flush()
            buffer.write(digest.digest())
            return buffer.toByteArray()
        }

        internal fun decodeReceipt(fileName: String, bytes: ByteArray): Receipt {
            if (bytes.size < 4 + 1 + DIGEST_BYTES + 4 + 4 + DIGEST_BYTES) throw IOException("Truncated receipt")
            val bodyLength = bytes.size - DIGEST_BYTES
            val digest = MessageDigest.getInstance("SHA-256")
            val data = DataInputStream(DigestInputStream(ByteArrayInputStream(bytes, 0, bodyLength), digest))
            if (data.readInt() != RECEIPT_MAGIC || data.readUnsignedByte() != RECEIPT_VERSION) {
                throw IOException("Unsupported receipt format")
            }
            val rawHash = ByteArray(DIGEST_BYTES)
            data.readFully(rawHash)
            val rootId = "o-${ContentHash.hex(rawHash)}"
            val rootLen = data.readInt()
            if (rootLen !in 1..8 * 1024 * 1024) throw IOException("Invalid receipt root length")
            val rootBytes = ByteArray(rootLen)
            try {
                data.readFully(rootBytes)
            } catch (e: EOFException) {
                throw IOException("Truncated receipt root", e)
            }
            val packCount = data.readInt()
            if (packCount !in 0..65536) throw IOException("Invalid receipt pack count")
            val packs = List(packCount) {
                val packDigest = ByteArray(DIGEST_BYTES).also(data::readFully)
                val indexDigest = ByteArray(DIGEST_BYTES).also(data::readFully)
                val nameLen = data.readUnsignedShort()
                val nameBytes = ByteArray(nameLen).also(data::readFully)
                val name = String(nameBytes, Charsets.UTF_8)
                if (!name.matches(PACK_NAME)) throw IOException("Invalid pack name in receipt")
                PackRef(name, IndexedDeltaPack.Address(ContentHash.hex(packDigest), ContentHash.hex(indexDigest)))
            }
            if (data.read() != -1) throw IOException("Trailing bytes in receipt")
            val actualDigest = digest.digest()
            val expectedDigest = bytes.copyOfRange(bodyLength, bytes.size)
            if (!actualDigest.contentEquals(expectedDigest)) throw IOException("Damaged receipt checksum")
            return Receipt(fileName, rootId, rootBytes, packs)
        }

        private fun decodeHex(hash: String) = ByteArray(DIGEST_BYTES) { index ->
            val digit = index * 2
            ((hash[digit].digitToInt(16) shl 4) or hash[digit + 1].digitToInt(16)).toByte()
        }
    }
}
