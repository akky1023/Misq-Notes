package jp.handwriting.note.storage

import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalRootDependenciesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun reusesDecodedDependenciesForTheSameVerifiedLocalRoot() {
        val source = ImmutableNoteStore(temporary.newFolder())
        val root = revision(source)
        val replica = ImmutableNoteStore(temporary.newFolder())
        assertEquals(root, replica.importCommit(root.id, source.objectBytes(root.id)))

        val dependencies = replica.localRootDependencies(root.id)
        assertEquals(ImmutableNoteStore.RootDependencies(root), dependencies)
        assertSame(dependencies, replica.localRootDependencies(root.id))
    }

    @Test fun cachedDependenciesStillRejectSameSizeAndTimestampChanges() {
        val store = ImmutableNoteStore(temporary.newFolder())
        val root = revision(store)
        val dependencies = checkNotNull(store.localRootDependencies(root.id))
        val file = File(store.directory, "objects/${root.id}")
        val original = file.readBytes()
        val modifiedAt = file.lastModified()
        file.writeBytes(original.copyOf().also { it[0] = 0 })
        assertTrue(file.setLastModified(modifiedAt))
        assertEquals(original.size.toLong(), file.length())
        assertEquals(modifiedAt, file.lastModified())

        assertThrows(IllegalArgumentException::class.java) { store.localRootDependencies(root.id) }
        file.writeBytes(original)
        assertSame(dependencies, store.localRootDependencies(root.id))
    }

    @Test fun missingCachedRootDoesNotTriggerARemoteFetch() {
        val store = ImmutableNoteStore(temporary.newFolder()) { error("Local dependency hints cannot fetch") }
        val root = revision(store)
        checkNotNull(store.localRootDependencies(root.id))
        assertTrue(File(store.directory, "objects/${root.id}").delete())
        assertNull(store.localRootDependencies(root.id))
    }

    private fun revision(store: ImmutableNoteStore): ImmutableNoteStore.Root {
        val initial = store.create(NoteInfo(UUID.randomUUID().toString(), "Local sync root", 0, 0))
        return store.saveThumbnail(initial, byteArrayOf(1, 2, 3))
    }
}
