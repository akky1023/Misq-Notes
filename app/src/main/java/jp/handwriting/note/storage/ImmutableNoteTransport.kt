package jp.handwriting.note.storage

import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Stable logical hashes, unique physical uploads. Incomplete files are never overwritten. */
internal class ImmutableNoteTransport(private val store: ImmutableNoteStore, private val remote: PackedFiles) {
    @Volatile private var inventory: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val sealed = mutableMapOf<String, String>()
    private var sealCandidates = emptyMap<String, List<String>>()
    private val commits = mutableMapOf<String, MutableMap<String, MutableList<String>>>()
    @Volatile private var acknowledged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val syncLock = ReentrantLock()
    private var completedSnapshot = false
    @Volatile private var inventoryRevision = 0L
    private val snapshot = ThreadLocal<Snapshot>()
    init { store.fetch = ::openLogical }

    private class Snapshot(val publication: PublicationProbe? = null)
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
        usingSnapshot(Snapshot(), block)
    }

    /** Publish against known document IDs when their presence can be confirmed cheaply. */
    fun publishAll(roots: List<ImmutableNoteStore.Root>) = syncLock.withLock {
        val fastPublication = if (completedSnapshot && snapshot.get() == null) synchronized(this) {
            if (sealed.size in 1..MAX_PUBLICATION_PROBES / 2) PublicationProbe(inventoryRevision) to sealed.values.toList() else null
        } else null
        if (fastPublication != null) {
            val (probe, checkedBodies) = fastPublication
            try {
                usingSnapshot(Snapshot(probe)) {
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
    @Synchronized private fun commitCopies(noteId: String, hash: String): List<String> =
        commits[noteId]?.get(hash)?.toList().orEmpty()

    @Synchronized private fun commitsFor(noteId: String): Map<String, List<String>> =
        commits[noteId]?.mapValues { it.value.toList() }.orEmpty()

    @Synchronized private fun rememberObject(id: String, name: String, seal: String) {
        inventory.add(name); inventory.add(seal)
        sealed[id] = name
        snapshot.get()?.publication?.let { probe ->
            probe.rememberWritten(name)
            probe.rememberWritten(seal)
        }
    }
    @Synchronized private fun refresh() {
        if (snapshot.get() != null) return
        val next = remote.names()
        if (inventory == next) return
        inventoryRevision++
        val lostSeal = sealed.entries.removeAll { (_, name) -> name !in next || sealName(name) !in next }
        if (lostSeal) acknowledged = java.util.concurrent.ConcurrentHashMap.newKeySet()
        inventory = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply { addAll(next) }
        commits.clear()
        val seals = mutableMapOf<String, MutableList<String>>()
        for (name in inventory) {
            when {
                name.startsWith("seal-") && name.matches(SEAL) ->
                    seals.getOrPut("o-${name.substring(5, 69)}") { mutableListOf() }.add(name)
                name.startsWith("commit-") && name.matches(COMMIT) -> indexCommit(name)
            }
        }
        sealCandidates = seals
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
            if (runCatching { remote.read(seal).contentEquals(expected) }.getOrDefault(false)) {
                sealed[id] = body
                return body
            }
        }
        return null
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
        val probe = snapshot.get()?.publication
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
            remote.write(seal, bytes); check(remote.read(seal).contentEquals(bytes))
            rememberObject(id, name, seal)
        }
        val hash = root.id.removePrefix("o-")
        val bytes = store.objectBytes(root.id)
        probe?.requireCurrentRevision()
        val alreadyPublished = commitCopies(root.info.id, hash).any { name ->
            probe?.requireListed(name)
            runCatching { remote.read(name).contentEquals(bytes) }.getOrDefault(false)
        }
        if (!alreadyPublished) {
            val name = "commit-${root.info.id}-$hash-${UUID.randomUUID()}"
            remote.write(name, bytes); check(remote.read(name).contentEquals(bytes)) { "External commit verification failed" }
            rememberCommit(name)
        }
        boundary += closure
    }
    fun receive(name: String, checkpoint: () -> Unit = {}): ImmutableNoteStore.Root {
        require(name.matches(COMMIT)); refresh(); require(name in inventory)
        val hash = "o-${name.substring(44, 108)}"
        remote.openRead(name).use { store.importObject(hash, it) }
        return store.root(hash).also { verifyIncoming(it, name.substring(7, 43), checkpoint) }
    }
    private fun verifyIncoming(root: ImmutableNoteStore.Root, noteId: String, checkpoint: () -> Unit = {}) {
        require(root.info.id == noteId)
        val closure = store.closure(root); checkpoint()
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
    fun heads(noteId: String): List<ImmutableNoteStore.Root> {
        refresh()
        // Torn advertisements were never committed. Valid advertisements with missing
        // dependencies cause an error, preserving the previously installed healthy state.
        val roots = linkedMapOf<String, ImmutableNoteStore.Root>()
        for ((hash, names) in commitsFor(noteId)) {
            val bytes = names.firstNotNullOfOrNull { name ->
                runCatching { remote.read(name).takeIf { ContentHash.digest(it) == hash } }.getOrNull()
            } ?: continue
            val id = "o-$hash"
            bytes.inputStream().use { store.importObject(id, it) }
            roots[id] = store.root(id)
        }
        val ancestors = mutableSetOf<String>(); val pending = java.util.ArrayDeque<String>()
        roots.values.forEach { it.parents.forEach(pending::add) }
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (ancestors.add(id)) (roots[id] ?: store.root(id)).parents.forEach(pending::add)
        }
        return roots.values.filter { it.id !in ancestors }.onEach { verifyIncoming(it, noteId) }
    }
    companion object {
        // Random SAF lookups are preferable to listing large folders only for small closures.
        private const val MAX_PUBLICATION_PROBES = 64
        private fun sealName(body: String) = "seal-${body.removePrefix("object-")}"
        private val SEAL = Regex("seal-[a-f0-9]{64}-[a-f0-9-]{36}")
        private val COMMIT = Regex("commit-[a-f0-9-]{36}-[a-f0-9]{64}-[a-f0-9-]{36}")
    }
}
