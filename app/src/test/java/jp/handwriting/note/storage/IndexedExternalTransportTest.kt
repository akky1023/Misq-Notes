package jp.handwriting.note.storage

import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IndexedExternalTransportTest {
    @get:Rule val temporary = TemporaryFolder()

    internal class MemoryDirectory : RemoteDirectory {
        val subdirs = ConcurrentHashMap<String, MemoryDirectory>()
        val files = MemoryFiles()
        val dirListCalls = AtomicInteger(0)

        override fun childDirectories(): Set<String> {
            dirListCalls.incrementAndGet()
            return subdirs.keys.toSet()
        }

        override fun hasChildDirectory(name: String): Boolean = subdirs.containsKey(name)

        override fun directory(name: String): RemoteDirectory =
            subdirs.computeIfAbsent(name) { MemoryDirectory() }

        override fun files(): PackedFiles = files
    }

    internal class MemoryFiles : PackedFiles {
        val data = ConcurrentHashMap<String, ByteArray>()
        val listCalls = AtomicInteger(0)

        override fun names(): Set<String> {
            listCalls.incrementAndGet()
            return data.keys.toSet()
        }

        override fun read(name: String): ByteArray =
            data[name]?.copyOf() ?: throw NoSuchElementException("Missing: $name")

        override fun openRead(name: String) = ByteArrayInputStream(read(name))

        override fun write(name: String, bytes: ByteArray) {
            val prev = data.putIfAbsent(name, bytes.copyOf())
            if (prev != null) check(prev.contentEquals(bytes))
        }

        override fun delete(name: String) {
            data.remove(name)
        }
    }

    @Test fun publishesDeltaPacksWithoutListingPacksAndReceivesLazily() {
        val remote = MemoryDirectory()
        val source = ImmutableNoteStore(temporary.newFolder("source"))
        val writer = IndexedExternalTransport(source, remote)

        val noteId = UUID.randomUUID().toString()
        val first = source.create(NoteInfo(noteId, "First", 1L, 1L))
        val thumb1 = ByteArray(16 * 1024) { (it % 199).toByte() }
        val second = source.saveThumbnail(first, thumb1)
        writer.publish(second)

        val packsRoot = remote.subdirs["packs"]!!
        assertEquals(0, packsRoot.dirListCalls.get())
        val initialPackCount = packsRoot.subdirs.values.sumOf { it.files.data.size }
        assertEquals(1, initialPackCount)

        // Second publish in same process should not list notes or packs at all.
        val noteDir = remote.subdirs["notes"]!!.subdirs[noteId]!!
        val listBefore = noteDir.files.listCalls.get()
        val thumb2 = ByteArray(16 * 1024) { ((it + 37) % 199).toByte() }
        val third = source.saveThumbnail(second, thumb2)
        writer.publish(third)
        assertEquals(listBefore, noteDir.files.listCalls.get())
        assertEquals(0, packsRoot.dirListCalls.get())
        assertEquals(2, packsRoot.subdirs.values.sumOf { it.files.data.size })

        // Cold receiver discovers notes, verifies head, and lazily fetches thumbnail via O(1) pack lookup.
        val receiverStore = ImmutableNoteStore(temporary.newFolder("receiver"))
        val receiver = IndexedExternalTransport(receiverStore, remote)
        assertEquals(setOf(noteId), receiver.noteIds())
        val received = receiver.heads(noteId).single()
        assertEquals(third.id, received.id)
        assertEquals(0, packsRoot.dirListCalls.get())
        assertArrayEquals(thumb2, receiverStore.thumbnail(received))
        receiverStore.verify(received)
    }

    @Test fun concurrentEditsProduceDivergentHeadsAndMissingPackFailsSafely() {
        val remote = MemoryDirectory()
        val peerA = ImmutableNoteStore(temporary.newFolder("peerA"))
        val peerB = ImmutableNoteStore(temporary.newFolder("peerB"))
        val transportA = IndexedExternalTransport(peerA, remote)
        val transportB = IndexedExternalTransport(peerB, remote)

        val noteId = UUID.randomUUID().toString()
        val base = peerA.create(NoteInfo(noteId, "Shared", 1L, 1L))
        transportA.publish(base)

        val importedBase = transportB.heads(noteId).single()
        peerB.install(importedBase)

        val branchA = peerA.saveThumbnail(base, "branch-A".toByteArray())
        val branchB = peerB.saveThumbnail(importedBase, "branch-B".toByteArray())
        transportA.publish(branchA)
        transportB.publish(branchB)

        val observerStore = ImmutableNoteStore(temporary.newFolder("observer"))
        val observer = IndexedExternalTransport(observerStore, remote)
        val heads = observer.heads(noteId)
        assertEquals(setOf(branchA.id, branchB.id), heads.map { it.id }.toSet())

        // Remove all packs and verify cold receiver rejects incomplete state.
        val packsRoot = remote.subdirs["packs"]!!
        packsRoot.subdirs.values.forEach { it.files.data.clear() }
        val freshObserver = IndexedExternalTransport(ImmutableNoteStore(temporary.newFolder("fresh")), remote)
        assertThrows(IOException::class.java) { freshObserver.heads(noteId) }
    }

    @Test fun restartedWriterSkipsAlreadyPublishedRootWithoutReuploading() {
        val remote = MemoryDirectory()
        val source = ImmutableNoteStore(temporary.newFolder("source"))
        val noteId = UUID.randomUUID().toString()
        val root = source.saveThumbnail(source.create(NoteInfo(noteId, "Restart", 1L, 1L)), "thumb".toByteArray())

        IndexedExternalTransport(source, remote).publish(root)
        val packsBefore = remote.subdirs["packs"]!!.subdirs.values.sumOf { it.files.data.size }
        val receiptsBefore = remote.subdirs["notes"]!!.subdirs[noteId]!!.files.data.size

        IndexedExternalTransport(source, remote).publish(root)
        val packsAfter = remote.subdirs["packs"]!!.subdirs.values.sumOf { it.files.data.size }
        val receiptsAfter = remote.subdirs["notes"]!!.subdirs[noteId]!!.files.data.size

        assertEquals(packsBefore, packsAfter)
        assertEquals(receiptsBefore, receiptsAfter)
        assertTrue(packsBefore == 1 && receiptsBefore == 1)
    }

    @Test fun compactionAndPruningKeepSingleReceiptAndMinimumPacksWithoutListingPacks() {
        val remote = MemoryDirectory()
        val source = ImmutableNoteStore(temporary.newFolder("source"))
        val writer = IndexedExternalTransport(source, remote, compactPackThreshold = 4)

        val noteId = UUID.randomUUID().toString()
        var current = source.create(NoteInfo(noteId, "Compactable", 1L, 1L))
        writer.publish(current)
        repeat(6) { step ->
            current = source.saveThumbnail(current, "thumb-$step-${"x".repeat(512)}".toByteArray())
            writer.publish(current)
        }

        val noteFiles = remote.subdirs["notes"]!!.subdirs[noteId]!!.files
        val packsRoot = remote.subdirs["packs"]!!
        assertTrue("Expected multiple receipts before pruning", noteFiles.data.size > 1)
        assertTrue("Expected multiple packs before pruning", packsRoot.subdirs.values.sumOf { it.files.data.size } > 1)

        writer.pruneObsolete()

        assertEquals(1, noteFiles.data.size)
        val remainingPacks = packsRoot.subdirs.values.sumOf { it.files.data.size }
        assertTrue("Expected compacted pack count <= 3, got $remainingPacks", remainingPacks in 1..3)
        assertEquals(0, packsRoot.dirListCalls.get())

        // Cold receiver can still fully restore and verify the latest state after pruning.
        val receiverStore = ImmutableNoteStore(temporary.newFolder("receiver"))
        val receiver = IndexedExternalTransport(receiverStore, remote)
        val received = receiver.heads(noteId).single()
        assertEquals(current.id, received.id)
        assertArrayEquals(source.thumbnail(current), receiverStore.thumbnail(received))
        receiverStore.verify(received)
    }

    @Test fun pruningPreservesDivergentBranchesAndTheirPacks() {
        val remote = MemoryDirectory()
        val peerA = ImmutableNoteStore(temporary.newFolder("peerA"))
        val peerB = ImmutableNoteStore(temporary.newFolder("peerB"))
        val transportA = IndexedExternalTransport(peerA, remote)
        val transportB = IndexedExternalTransport(peerB, remote)

        val noteId = UUID.randomUUID().toString()
        val base = peerA.create(NoteInfo(noteId, "Divergent", 1L, 1L))
        transportA.publish(base)
        val importedBase = transportB.heads(noteId).single()
        peerB.install(importedBase)

        val branchA = peerA.saveThumbnail(base, "branch-A".toByteArray())
        val branchB = peerB.saveThumbnail(importedBase, "branch-B".toByteArray())
        transportA.publish(branchA)
        transportB.publish(branchB)

        transportA.pruneObsolete()

        val observerStore = ImmutableNoteStore(temporary.newFolder("observer"))
        val observer = IndexedExternalTransport(observerStore, remote)
        val heads = observer.heads(noteId)
        assertEquals(setOf(branchA.id, branchB.id), heads.map { it.id }.toSet())
    }
}
