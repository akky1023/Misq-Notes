package jp.handwriting.note.storage

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Stable logical hashes, unique physical uploads. Incomplete files are never overwritten. */
internal class ImmutableNoteTransport(private val store: ImmutableNoteStore, private val remote: PackedFiles) {
    @Volatile private var inventory: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val sealed = mutableMapOf<String, String>()
    private val sealCandidates = mutableMapOf<String, MutableList<String>>()
    private val commits = mutableMapOf<String, MutableMap<String, MutableList<String>>>()
    @Volatile private var acknowledged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val syncLock = ReentrantLock()
    private var completedSnapshot = false
    @Volatile private var inventoryRevision = 0L
    private val snapshot = ThreadLocal<Snapshot>()
    init { store.fetch = ::openLogical }

    private class Snapshot(val revision: Long, val publication: PublicationProbe? = null) {
        val verifiedAdvertisements = mutableSetOf<String>()
    }
    private class InventoryRefreshRequired : IOException()
    private inner class PublicationProbe(private val expectedRevision: Long) {
        private val checked = mutableSetOf<String>()
        private var probes = 0

        fun requireListed(name: String) {
            requireCurrentRevision()
            if (name in checked) return
            if (probes++ >= MAX_PUBLICATION_PROBES || !remote.isStillListed(name)) throw InventoryRefreshRequired()
            checked.add(name)
        }

        fun requireCurrentRevision() {
            if (inventoryRevision != expectedRevision) throw InventoryRefreshRequired()
        }

        fun rememberWritten(name: String) { checked.add(name) }
    }

    private fun <T> usingSnapshot(value: Snapshot, block: () -> T): T {
        check(snapshot.get() == null)
        completedSnapshot = false
        snapshot.set(value)
        try {
            return block().also { completedSnapshot = true }
        } finally {
            snapshot.remove()
        }
    }

    /** One synchronous sync pass reuses its checked inventory; later passes see new writers. */
    fun <T> withInventorySnapshot(block: () -> T): T = syncLock.withLock {
        if (snapshot.get() != null) return block()
        completedSnapshot = false
        refresh()
        usingSnapshot(Snapshot(inventoryRevision), block)
    }

    /** Publish against known document IDs when their presence can be confirmed cheaply. */
    fun publishAll(roots: List<ImmutableNoteStore.Root>) = syncLock.withLock {
        val fastPublication = if (completedSnapshot && snapshot.get() == null) synchronized(this) {
            if (sealed.size in 1..MAX_PUBLICATION_PROBES / 2) PublicationProbe(inventoryRevision) to sealed.values.toList() else null
        } else null
        if (fastPublication != null) {
            val (probe, checkedBodies) = fastPublication
            try {
                usingSnapshot(Snapshot(inventoryRevision, probe)) {
                    // The acknowledged closure boundary skips traversal of these dependencies.
                    checkedBodies.forEach { body ->
                        probe.requireListed(body)
                        probe.requireListed(sealName(body))
                    }
                    roots.forEach { publish(it) }
                    probe.requireCurrentRevision()
                }
                return
            } catch (_: InventoryRefreshRequired) {
                // Published objects are immutable, so the same roots can safely be retried.
            }
        }
        withInventorySnapshot { roots.forEach { publish(it) } }
    }

    @Synchronized private fun rememberCommit(name: String) {
        if (inventory.add(name)) indexCommit(name)
        snapshot.get()?.publication?.rememberWritten(name)
    }
    private fun indexCommit(name: String) {
        val noteId = name.substring(7, 43)
        val hash = name.substring(44, 108)
        commits.getOrPut(noteId) { mutableMapOf() }.getOrPut(hash) { mutableListOf() }.add(name)
    }
    private fun indexName(name: String) {
        when {
            name.startsWith("seal-") && name.matches(SEAL) ->
                sealCandidates.getOrPut("o-${name.substring(5, 69)}") { mutableListOf() }.add(name)
            name.startsWith("commit-") && name.matches(COMMIT) -> indexCommit(name)
        }
    }
    @Synchronized private fun commitCopies(noteId: String, hash: String): List<String> =
        commits[noteId]?.get(hash)?.toList().orEmpty()

    @Synchronized private fun commitsFor(noteId: String): Map<String, List<String>> =
        commits[noteId]?.mapValues { it.value.toList() }.orEmpty()

    @Synchronized private fun rememberObject(id: String, name: String, seal: String) {
        inventory.add(name)
        if (inventory.add(seal)) indexName(seal)
        sealed[id] = name
        snapshot.get()?.publication?.let { probe ->
            probe.rememberWritten(name)
            probe.rememberWritten(seal)
        }
    }
    @Synchronized private fun refresh() {
        if (snapshot.get() != null) return
        val next = remote.names()
        val previous = inventory
        if (next.size >= previous.size && next.containsAll(previous)) {
            if (next.size == previous.size) return
            inventoryRevision++
            // Most writers only append. Keep the verified seals and existing name indexes.
            next.forEach { name -> if (previous.add(name)) indexName(name) }
            return
        }
        inventoryRevision++
        val lostSeal = sealed.entries.removeAll { (_, name) -> name !in next || sealName(name) !in next }
        if (lostSeal) acknowledged = java.util.concurrent.ConcurrentHashMap.newKeySet()
        inventory = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply { addAll(next) }
        commits.clear()
        sealCandidates.clear()
        inventory.forEach(::indexName)
    }
    /** Validate a seal when its object is needed by a published or received revision. */
    @Synchronized private fun sealedBody(id: String): String? {
        val probe = snapshot.get()?.publication
        sealed[id]?.let { body ->
            probe?.requireListed(body)
            probe?.requireListed(sealName(body))
            return body
        }
        val expected = id.removePrefix("o-").toByteArray(Charsets.US_ASCII)
        for (seal in sealCandidates[id].orEmpty()) {
            val body = "object-${seal.removePrefix("seal-")}"
            if (body !in inventory) continue
            probe?.requireListed(body)
            probe?.requireListed(seal)
            if (matchesSeal(seal, expected)) {
                sealed[id] = body
                return body
            }
        }
        return null
    }
    private fun matchesSeal(name: String, expected: ByteArray): Boolean = runCatching {
        // A valid seal consists of the 64-byte ASCII hash and EOF.
        val received = ByteArray(expected.size)
        DataInputStream(remote.openRead(name)).use { input ->
            input.readFully(received)
            received.contentEquals(expected) && input.read() == -1
        }
    }.getOrDefault(false)

    private fun matchesAdvertisement(name: String, expected: ByteArray): Boolean = remote.openRead(name).use { raw ->
        val input = DataInputStream(raw)
        val buffer = ByteArray(minOf(8192, expected.size))
        var offset = 0
        while (offset < expected.size) {
            val count = minOf(buffer.size, expected.size - offset)
            try { input.readFully(buffer, 0, count) } catch (_: EOFException) { return false }
            for (i in 0 until count) if (buffer[i] != expected[offset + i]) return false
            offset += count
        }
        input.read() == -1
    }
    private fun openLogical(id: String): InputStream {
        val body = sealedBody(id) ?: when {
            snapshot.get() == null -> {
                refresh()
                sealedBody(id)
            }
            snapshot.get()?.publication != null -> throw InventoryRefreshRequired()
            else -> null
        }
        return remote.openRead(body ?: throw IOException("Uncommitted or missing external object: $id"))
    }
    fun publish(root: ImmutableNoteStore.Root, checkpoint: () -> Unit = {}) = syncLock.withLock {
        refresh()
        val pass = snapshot.get()
        val probe = pass?.publication
        probe?.requireCurrentRevision()
        // A refresh clears this boundary if any previously checked dependency disappears.
        val boundary = acknowledged
        val closure = store.closure(root, boundary)
        closure.forEach { id ->
            checkpoint()
            val existing = sealedBody(id)
            if (existing != null) return@forEach
            val suffix = "${id.removePrefix("o-")}-${UUID.randomUUID()}"
            val name = "object-$suffix"
            store.openObject(id).use { remote.writeStream(name, it) }
            check(remote.digest(name) == id.removePrefix("o-")) { "External object verification failed" }
            val seal = "seal-$suffix"; val bytes = id.removePrefix("o-").toByteArray(Charsets.US_ASCII)
            remote.write(seal, bytes); check(matchesSeal(seal, bytes))
            rememberObject(id, name, seal)
        }
        val hash = root.id.removePrefix("o-")
        val bytes = store.objectBytes(root.id)
        probe?.requireCurrentRevision()
        val existing = commitCopies(root.info.id, hash).firstOrNull { name ->
            probe?.requireListed(name)
            runCatching { matchesAdvertisement(name, bytes) }.getOrDefault(false)
        }
        val verified = existing ?: run {
            val name = "commit-${root.info.id}-$hash-${UUID.randomUUID()}"
            remote.write(name, bytes)
            check(matchesAdvertisement(name, bytes)) { "External commit verification failed" }
            rememberCommit(name)
            name
        }
        pass?.verifiedAdvertisements?.add(verified)
        boundary += closure
    }
    fun receive(name: String, checkpoint: () -> Unit = {}): ImmutableNoteStore.Root {
        require(name.matches(COMMIT)); refresh(); require(name in inventory)
        val hash = "o-${name.substring(44, 108)}"
        remote.openRead(name).use { store.importObject(hash, it) }
        return store.root(hash).also { verifyIncoming(it, name.substring(7, 43), checkpoint) }
    }
    private fun verifyIncoming(root: ImmutableNoteStore.Root, noteId: String, checkpoint: () -> Unit = {},
        verified: Map<String, ImmutableNoteStore.RootDependencies> = emptyMap()) {
        require(root.info.id == noteId)
        val closure = store.closureFromVerifiedRoots(root, verified); checkpoint()
        if (closure.any { sealedBody(it) == null }) throw IOException("Incomplete incoming state; previous state has been retained")
        store.verify(root, bodies = false)
    }
    fun noteIds(): Set<String> {
        refresh()
        return synchronized(this) { commits.keys.toSet() }
    }
    fun verifyRemote(root: ImmutableNoteStore.Root, checkpoint: () -> Unit = {}) {
        refresh()
        store.closure(root).forEach { id ->
            checkpoint()
            val name = sealedBody(id) ?: throw IOException("Missing committed object: $id")
            check(remote.digest(name) == id.removePrefix("o-")) { "Damaged committed object: $id" }
        }
    }
    fun heads(noteId: String): List<ImmutableNoteStore.Root> = store.batchObjectNames {
        refresh()
        val candidates = commitsFor(noteId).mapKeys { (hash, _) -> "o-$hash" }
        val parents = mutableMapOf<String, List<String>?>()
        val verified = mutableMapOf<String, ImmutableNoteStore.RootDependencies>()
        var remainingDependencyRefs = MAX_RETAINED_DEPENDENCY_REFS
        fun remember(id: String, dependencies: ImmutableNoteStore.RootDependencies) {
            parents[id] = dependencies.parents
            if (verified.size < MAX_RETAINED_ROOTS && dependencies.referenceCount <= remainingDependencyRefs && id !in verified) {
                verified[id] = dependencies
                remainingDependencyRefs -= dependencies.referenceCount
            }
        }
        fun remember(root: ImmutableNoteStore.Root) = remember(root.id, ImmutableNoteStore.RootDependencies(root))
        fun localParents(id: String): List<String>? {
            if (id in parents) return parents[id]
            val dependencies = try { store.localRootDependencies(id) } catch (_: Exception) { null }
            if (dependencies != null) remember(id, dependencies) else parents[id] = null
            return dependencies?.parents
        }

        // Discover remote revisions absent from the local graph before ordering candidates.
        val checked = mutableMapOf<String, ImmutableNoteStore.Root?>()
        for ((id, names) in candidates) {
            if (localParents(id) != null) continue
            val root = readCommit(id, names)
            checked[id] = root
            if (root != null) remember(root)
        }

        val ancestors = mutableSetOf<String>()
        val found = mutableListOf<ImmutableNoteStore.Root>()
        val pending = java.util.ArrayDeque<String>()
        for (id in newestFirst(candidates.keys, ::localParents)) {
            if (id in ancestors) continue
            // An advertisement must match its hash before it can hide any ancestors.
            val root = (if (id in checked) checked[id] else readCommit(id, candidates.getValue(id))) ?: continue
            found.add(root)
            root.parents.forEach(pending::add)
            while (pending.isNotEmpty()) {
                val ancestor = pending.removeFirst()
                if (ancestors.add(ancestor)) {
                    val links = localParents(ancestor) ?: store.root(ancestor).also(::remember).parents
                    links.forEach(pending::add)
                }
            }
        }
        // Missing dependencies of a valid head still fail the receive pass.
        found.filter { it.id !in ancestors }.onEach { verifyIncoming(it, noteId, verified = verified) }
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

    private fun readCommit(id: String, names: List<String>): ImmutableNoteStore.Root? {
        val pass = snapshot.get()
        if (pass != null && pass.revision == inventoryRevision && names.any(pass.verifiedAdvertisements::contains)) {
            // The same pass already compared these remote bytes to the SHA-verified local object.
            // Still authenticate the local root and verify the received head's dependency closure.
            store.localRoot(id)?.let { return it }
        }
        return names.firstNotNullOfOrNull { name ->
            val bytes = runCatching { remote.read(name) }.getOrNull() ?: return@firstNotNullOfOrNull null
            store.importCommit(id, bytes)
        }
    }
    companion object {
        // Random SAF lookups are preferable to listing large folders only for small closures.
        private const val MAX_PUBLICATION_PROBES = 64
        // Long histories keep parent links, with a separate budget for closure metadata.
        private const val MAX_RETAINED_ROOTS = 1024
        private const val MAX_RETAINED_DEPENDENCY_REFS = 32 * 1024
        private fun sealName(body: String) = "seal-${body.removePrefix("object-")}"
        private val SEAL = Regex("seal-[a-f0-9]{64}-[a-f0-9-]{36}")
        private val COMMIT = Regex("commit-[a-f0-9-]{36}-[a-f0-9]{64}-[a-f0-9-]{36}")
    }
}
