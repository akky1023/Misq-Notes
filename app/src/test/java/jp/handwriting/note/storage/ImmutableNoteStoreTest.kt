package jp.handwriting.note.storage

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import jp.handwriting.note.editor.ViewPosition
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImmutableNoteStoreTest {
    @Test fun oversizedRemoteSealIsRejectedWithoutReadingItsTail() {
        val sender = ImmutableNoteStore(temp.newFolder())
        val initial = sender.importNote(source())
        val backing = Memory()
        val publisher = ImmutableNoteTransport(sender, backing)
        publisher.publish(initial)
        var oversizedSeal: String? = null
        var bytesRead = 0
        var closed = false
        val remote = object : PackedFiles by backing {
            override fun openRead(name: String): InputStream {
                if (name != oversizedSeal) return backing.openRead(name)
                val hash = backing.data.getValue(name)
                return object : InputStream() {
                    override fun read(): Int {
                        val offset = bytesRead++
                        check(offset <= hash.size) { "Oversized seal tail was read" }
                        return if (offset < hash.size) hash[offset].toInt() else 1
                    }

                    override fun close() {
                        closed = true
                    }
                }
            }
        }
        val receiverStore = ImmutableNoteStore(temp.newFolder())
        val receiver = ImmutableNoteTransport(receiverStore, remote)
        receiverStore.install(receiver.withInventorySnapshot { receiver.heads(initial.info.id).single() })

        val next = sender.saveThumbnail(initial, byteArrayOf(42))
        publisher.publish(next)
        oversizedSeal = backing.data.keys.single { it.startsWith("seal-${next.id.removePrefix("o-")}-") }
        assertThrows(IOException::class.java) {
            receiver.withInventorySnapshot { receiver.heads(initial.info.id) }
        }
        assertEquals(65, bytesRead)
        assertTrue(closed)
        assertEquals(initial.id, receiverStore.current(initial.info.id)?.id)
    }

    @Test fun libraryChangesFlushObjectNamesOnceBeforeInstallingEachHead() {
        var flushes = 0
        var failFlush = false
        val store = ImmutableNoteStore(temp.newFolder(), null) {
            flushes++
            if (failFlush) throw IOException("Cannot flush object names")
        }
        val library = Format3Library(store, temp.newFolder())
        val id = library.create("Notebook", NotePaper(), 0).info.id
        assertEquals(1, flushes)

        failFlush = true
        assertThrows(IOException::class.java) { library.rename(id, "New title") }
        assertEquals(2, flushes)
        assertEquals("Notebook", library.manifest(id).info.title)

        failFlush = false
        library.rename(id, "New title")
        assertEquals(3, flushes)
        assertEquals("New title", library.manifest(id).info.title)

        val preview = byteArrayOf(42)
        library.saveThumbnail(id, preview)
        assertEquals(4, flushes)
        assertArrayEquals(preview, library.thumbnail(id))

        library.delete(id)
        assertEquals(5, flushes)
        assertFalse(library.contains(id))
    }

    @Test fun receivingFlushesObjectNamesOnceBeforeExposingTheResult() {
        val sender = ImmutableNoteStore(temp.newFolder())
        val initial = sender.importNote(source())
        val remote = Memory()
        val upload = ImmutableNoteTransport(sender, remote)
        upload.publish(initial)
        var latest = initial
        repeat(5) { version ->
            latest = sender.saveThumbnail(latest, byteArrayOf(version.toByte()))
            upload.publish(latest)
        }
        var flushes = 0
        var rejectFlush = true
        val receiver = ImmutableNoteStore(temp.newFolder(), null) {
            flushes++
            if (rejectFlush) throw IOException("Object directory could not be synced")
        }
        val download = ImmutableNoteTransport(receiver, remote)
        assertThrows(IOException::class.java) { download.heads(initial.info.id) }
        assertEquals(1, flushes)
        assertNull(receiver.current(initial.info.id))

        rejectFlush = false
        val head = download.heads(initial.info.id).single()
        assertEquals(2, flushes)
        receiver.install(head, validate = false)
        assertEquals(latest.id, receiver.current(initial.info.id)?.id)
        assertEquals(3, flushes)
    }

    @Test fun installingWhileAnotherWriterBatchesObjectsRequiresItsOwnDurabilityBarrier() {
        val writer = ImmutableNoteStore(temp.newFolder())
        val original = writer.importNote(source())
        writer.install(original)
        val competing = ImmutableNoteStore(writer.directory, null) { throw IOException("Cannot flush object names") }
        writer.batchObjectNames {
            val update = writer.saveThumbnail(original, byteArrayOf(42))
            assertThrows(IOException::class.java) { competing.install(update, validate = false) }
            assertEquals(original.id, writer.current(original.info.id)?.id)
        }
    }

    @get:Rule val temp = TemporaryFolder()

    @Test fun closingSessionPublishesOnlyNetChangesAndKeepsStrokeEntities() {
        val store = ImmutableNoteStore(temp.newFolder())
        val noteId = UUID.randomUUID().toString()
        val info = NoteInfo(noteId, "Opening title", 1, 1)
        fun ref(id: Long) = StrokeRef(id, UUID.randomUUID().toString())
        fun placement(y: Float) = StrokePlacement(y, y, y + 10f)
        fun entry(ref: StrokeRef, y: Float, value: Byte) = ref to (placement(y) to byteArrayOf(value))
        val original = ref(1)
        val moved = ref(2)
        val erased = ref(3)
        val restored = ref(4)
        val untouched = ref(513)
        val empty = store.create(info)
        val initial = store.edit(empty, info, 514, emptySet(), listOf(
            entry(original, 100f, 1), entry(moved, 200f, 2), entry(erased, 300f, 3),
            entry(restored, 400f, 4), entry(untouched, 9000f, 5),
        ))
        val base = store.edit(initial, info, 514, setOf(restored.id), emptyList())
        val openingEvents = store.history(base).first
        val openingRows = store.find(base, setOf(original.id, moved.id, erased.id))
        val untouchedPage = base.pages.single { it.top == 9000f }

        val intermediate = ref(original.id)
        val surviving = ref(514)
        val discarded = ref(515)
        val first = store.edit(base, info, 516, emptySet(), listOf(
            entry(intermediate, 100f, 6), entry(surviving, 100f, 7), entry(discarded, 100f, 8),
        ))
        val mixedPack = store.find(first, setOf(surviving.id, discarded.id)).values.map { it.body.objectId }.distinct().single()
        val finalRef = ref(original.id)
        val closedInfo = info.copy(title = "Closed title", updatedAt = 2, paper = NotePaper(pattern = PaperPattern.GRID))
        val draft = store.edit(first, closedInfo, 516, setOf(erased.id, discarded.id), listOf(
            entry(finalRef, 3100f, 9), moved to (placement(2500f) to ByteArray(0)), entry(restored, 400f, 4),
        ))
        store.install(draft, validate = false)
        val cold = ImmutableNoteStore(store.directory) { error("Unexpected object fetch: $it") }
        val library = Format3Library(cold, temp.newFolder())
        val unread = listOf(untouchedPage.objectId, checkNotNull(base.history)).associate { objectId ->
            val file = File(store.directory, "objects/$objectId")
            file to file.readBytes().also { assertTrue(file.delete()) }
        }
        val compact = try {
            library.prepareEditSession(noteId, base.id)
        } finally {
            unread.forEach { (file, bytes) -> file.writeBytes(bytes) }
        }
        assertEquals(draft.id, cold.current(noteId)?.id)
        assertEquals(listOf(base.id), compact.parents)
        assertEquals(closedInfo, compact.info)
        assertTrue(untouchedPage in compact.pages)
        cold.verify(compact)
        val finalBody = cold.find(compact, setOf(finalRef.id)).getValue(finalRef.id).body
        assertEquals(store.find(draft, setOf(finalRef.id)).getValue(finalRef.id).body, finalBody)
        val rows = cold.find(compact, setOf(finalRef.id, moved.id, restored.id, surviving.id))
        assertEquals(openingRows.getValue(original.id).entity, rows.getValue(finalRef.id).entity)
        assertEquals(openingRows.getValue(moved.id).copy(placement = placement(2500f)), rows.getValue(moved.id))
        val (events, entities, bodies) = cold.history(compact)
        assertEquals(openingEvents, events.take(openingEvents.size))
        val addedEvents = events.drop(openingEvents.size).associateBy { it.entity }
        assertEquals(4, addedEvents.size)
        val erasedEvent = addedEvents.getValue(openingRows.getValue(erased.id).entity)
        assertNull(erasedEvent.blob)
        assertEquals(openingRows.getValue(erased.id).heads, erasedEvent.parents)
        val restoreEvent = addedEvents.getValue(entities.getValue(restored.id))
        assertEquals(listOf(openingEvents.last().version), restoreEvent.parents)
        assertEquals(restored.storageId, restoreEvent.blob)
        assertFalse(intermediate.storageId in bodies)
        assertFalse(discarded.storageId in bodies)
        assertArrayEquals(byteArrayOf(7), cold.read(compact, listOf(surviving)).single().second)
        val closure = cold.closure(compact)
        assertTrue(listOf(first.id, draft.id, checkNotNull(first.history), checkNotNull(draft.history), mixedPack).none { it in closure })
        val remote = Memory()
        ImmutableNoteTransport(cold, remote).publish(compact)
        val advertisements = remote.data.keys.filter { it.startsWith("commit-$noteId-") }
        assertTrue(advertisements.single().startsWith("commit-$noteId-${compact.id.removePrefix("o-")}-"))
        assertTrue(remote.data.keys.none { it.startsWith("object-${mixedPack.removePrefix("o-")}-") })
    }

    @Test fun undoingAllInkChangesIgnoresViewportButKeepsPenPreferences() {
        val store = ImmutableNoteStore(temp.newFolder())
        val noteId = UUID.randomUUID().toString()
        val info = NoteInfo(noteId, "Undo", 1, 1)
        val original = StrokeRef(1, UUID.randomUUID().toString())
        val replacement = StrokeRef(1, UUID.randomUUID().toString())
        val transient = StrokeRef(2, UUID.randomUUID().toString())
        val placement = StrokePlacement(20f, 20f, 30f)
        val empty = store.create(info)
        val base = store.edit(empty, info, 2, emptySet(), listOf(original to (placement to byteArrayOf(1))))
        val edit = store.edit(base, info, 3, emptySet(), listOf(
            replacement to (placement to byteArrayOf(2)), transient to (placement to byteArrayOf(3)),
        ))
        val movedViewport = info.copy(updatedAt = 2, position = ViewPosition(top = 60f))
        val draft = store.edit(edit, movedViewport, 3, setOf(transient.id), listOf(original to (placement to byteArrayOf(1))))
        val objects = store.objectNames()
        assertEquals(base.id, store.squashEditSession(base, draft).id)
        assertEquals(objects, store.objectNames())

        val penPreferences = movedViewport.copy(size = 5f, color = 0xFF111111.toInt())
        val penEdit = store.edit(draft, penPreferences, 3, emptySet(), emptyList())
        val compact = store.squashEditSession(base, penEdit)
        assertEquals(penPreferences, compact.info)
        assertEquals(listOf(base.id), compact.parents)
        assertEquals(base.history, compact.history)
        assertEquals(base.pages, compact.pages)
    }

    @Test fun squashEditSessionRetainsOpeningBodyWhenUndoneStrokeReencodesDifferently() {
        val store = ImmutableNoteStore(temp.newFolder())
        val noteId = UUID.randomUUID().toString()
        val info = NoteInfo(noteId, "UndoReencode", 1, 1)
        val original = StrokeRef(1, UUID.randomUUID().toString())
        val added = StrokeRef(2, UUID.randomUUID().toString())
        val placement = StrokePlacement(20f, 20f, 30f)
        val originalBytes = byteArrayOf(1, 2, 3)
        val reencodedBytes = byteArrayOf(1, 2, 3, 4)
        val base = store.edit(store.create(info), info, 2, emptySet(), listOf(original to (placement to originalBytes)))
        val deleted = store.edit(base, info.copy(updatedAt = 2), 2, setOf(original.id), emptyList())
        val undoneOnly = store.edit(deleted, info.copy(updatedAt = 3), 2, emptySet(), listOf(original to (placement to reencodedBytes)))
        assertEquals(base.id, store.squashEditSession(base, undoneOnly).id)

        val undoneWithNew = store.edit(undoneOnly, info.copy(updatedAt = 4), 3, emptySet(), listOf(
            original to (placement to reencodedBytes),
            added to (placement to byteArrayOf(9, 9)),
        ))
        val compact = store.squashEditSession(base, undoneWithNew)
        store.verify(compact)
        assertArrayEquals(originalBytes, store.read(compact, listOf(original)).single().second)
    }

    @Test fun metadataCloseDiscardsInvalidDraftPreviewAndRepairsTheBackupAfterInterruption() {
        val store = ImmutableNoteStore(temp.newFolder())
        val noteId = UUID.randomUUID().toString()
        val info = NoteInfo(noteId, "Opening title", 1, 1)
        val base = store.saveThumbnail(store.create(info), byteArrayOf(1))
        val ref = StrokeRef(1, UUID.randomUUID().toString())
        val drawn = store.edit(base, info, 2, emptySet(), listOf(ref to (StrokePlacement(20f, 20f, 30f) to byteArrayOf(2))))
        val previewed = store.saveThumbnail(store.root(drawn.id), byteArrayOf(3))
        val draft = store.edit(previewed, info.copy(title = "Closed title", updatedAt = 2), 2, setOf(ref.id), emptyList())
        store.install(draft, validate = false)
        val compact = Format3Library(store, temp.newFolder()).prepareEditSession(noteId, base.id)
        assertEquals("Closed title", compact.info.title)
        assertEquals(base.history, compact.history)
        assertEquals(base.thumbnail, compact.thumbnail)
        assertEquals(store.previewKey(compact), compact.thumbnailKey)
        assertFalse(previewed.thumbnail in store.closure(compact))

        // Simulate interruption after installing the primary but before replacing its draft backup.
        store.install(compact, validate = false)
        val reopened = ImmutableNoteStore(store.directory)
        val library = Format3Library(reopened, temp.newFolder())
        library.installEditSession(reopened.root(compact.id), base.id)
        assertEquals(compact.id, reopened.current(noteId)?.id)
        File(store.directory, "heads/$noteId").writeBytes(byteArrayOf(4))
        assertEquals(base.id, reopened.current(noteId)?.id)
        assertTrue(reopened.recovered(noteId))
    }

    @Test fun lazyManifestPreservesPageOrderIndexedReadsAndIterationAcrossBoundaries() {
        val notes = MisqTestFiles(temp.newFolder()); val empty = notes.create("many pages")
        val refs = (1L..1025L).map { StrokeRef(it, UUID.randomUUID().toString()) }
        notes.save(empty.copy(strokes = refs, nextId = 1026), refs.associate {
            val y = (it.id % 3) * 1000f
            it.storageId to StrokePlacement(y, y, y + 10f)
        }) { byteArrayOf(7) }
        val store = ImmutableNoteStore(temp.newFolder()); val root = store.importNote(notes.document(empty.info.id))
        assertTrue(root.pages.size > 8)
        val expected = root.pages.flatMap { store.rows(it).map { row -> row.ref } }
        val cold = ImmutableNoteStore(store.directory) { error("Manifest must not read stroke bodies") }
        val strokes = cold.manifest(root).strokes
        assertEquals(expected.size, strokes.size)
        assertEquals(expected, strokes.toList())
        expected.indices.reversed().forEach { assertEquals(expected[it], strokes[it]) }
        assertEquals(expected.subList(254, 260), strokes.subList(254, 260))
        val iterator = strokes.iterator()
        expected.forEach { assertTrue(iterator.hasNext()); assertEquals(it, iterator.next()) }
        assertFalse(iterator.hasNext())
        assertThrows(NoSuchElementException::class.java) { iterator.next() }
        assertThrows(IllegalArgumentException::class.java) { strokes[-1] }
        assertThrows(IllegalArgumentException::class.java) { strokes[strokes.size] }
        val emptyStrokes = store.manifest(store.create(empty.info)).strokes
        assertEquals(0, emptyStrokes.size)
        assertFalse(emptyStrokes.iterator().hasNext())
    }
    @Test fun visibleReadStillValidatesUnrequestedBytesAndTrailingDataInTheSamePack() {
        val notes = MisqTestFiles(temp.newFolder()); val empty = notes.create("shared pack")
        val refs = (1L..4L).map { StrokeRef(it, UUID.randomUUID().toString()) }
        notes.save(empty.copy(strokes = refs, nextId = 5), refs.associate {
            val y = it.id * 100f
            it.storageId to StrokePlacement(y, y, y + 10f)
        }) { ByteArray(20000) { 7 } }
        val originalStore = ImmutableNoteStore(temp.newFolder())
        val root = originalStore.importNote(notes.document(empty.info.id))
        val store = ImmutableNoteStore(originalStore.directory)
        val rows = store.find(root, setOf(1, 2))
        val pack = rows.getValue(1).body.objectId
        assertEquals(pack, rows.getValue(2).body.objectId)
        assertEquals(listOf(refs[0]), store.visible(root, 100f, 110f, emptySet()).map { it.first })
        assertEquals(listOf(refs[1]), store.visible(root, 200f, 210f, emptySet()).map { it.first })
        assertEquals(refs.reversed(), store.read(root, refs.reversed()).map { it.first })
        val file = File(store.directory, "objects/$pack"); val original = file.readBytes()
        // Find the second body's payload, regardless of the UUID-dependent packing order.
        val input = java.io.DataInputStream(original.inputStream())
        input.readInt(); val count = input.readInt()
        var offset = -1
        repeat(count) {
            val id = input.readUTF(); val size = input.readInt()
            if (id == refs[1].storageId) offset = original.size - input.available()
            input.skipBytes(size)
        }
        assertTrue(offset >= 0)
        file.writeBytes(original.copyOf().also { it[offset] = 8 })
        assertThrows(IllegalArgumentException::class.java) { store.visible(root, 100f, 110f, emptySet()) }
        file.writeBytes(original + byteArrayOf(0))
        assertThrows(IllegalArgumentException::class.java) { store.visible(root, 100f, 110f, emptySet()) }
        file.writeBytes(original.copyOf(original.size - 1))
        assertThrows(Exception::class.java) { store.visible(root, 100f, 110f, emptySet()) }
        file.writeBytes(original)
        assertEquals(listOf(refs[1]), store.visible(root, 200f, 210f, emptySet()).map { it.first })
    }
    @Test fun verifiesVisibleRowsWithoutAliasingDuplicateIdsAcrossPages() {
        val store = ImmutableNoteStore(temp.newFolder())
        val base = store.create(NoteInfo(UUID.randomUUID().toString(), "Rows", 0, 0))
        val first = StrokeRef(1L, UUID.randomUUID().toString())
        fun row(ref: StrokeRef, y: Float, value: Byte) = store.edit(base, base.info, 3L, emptySet(),
            listOf(ref to (StrokePlacement(y, y, y + 10f) to byteArrayOf(value)))).pages.single()
        val early = row(first, 100f, 1)
        val repeatedStorage = row(StrokeRef(2L, first.storageId), 1100f, 2)
        val repeatedId = row(StrokeRef(1L, UUID.randomUUID().toString()), 1100f, 3)
        for (page in listOf(repeatedStorage, repeatedId)) {
            assertThrows(IllegalArgumentException::class.java) {
                store.verifiedVisible(base.copy(pages = listOf(early, page)), 0f, 2000f, emptySet(), checkpoint = {})
            }
        }
    }

    private fun source(): MisqFile {
        val notes = MisqTestFiles(temp.newFolder()); val empty = notes.create("source")
        val refs = (1L..3L).map { StrokeRef(it, UUID.randomUUID().toString()) }
        notes.save(empty.copy(strokes = refs, nextId = 4), refs.associate { it.storageId to StrokePlacement((it.id - 1) * 10000f, (it.id - 1) * 10000f, (it.id - 1) * 10000f + 20) }) {
            ByteArray(1024) { 7 }
        }
        return notes.document(empty.info.id)
    }
    private class Memory : PackedFiles {
        val data = linkedMapOf<String, ByteArray>(); var writes = 0; var failAt = Int.MAX_VALUE
        var inventories = 0
        var supportLookups = true
        var beforeLookup: (() -> Unit)? = null
        val lookups = mutableListOf<String>()
        val reads = mutableListOf<String>()
        override fun names() = data.keys.toSet().also { inventories++ }
        override fun isStillListed(name: String): Boolean {
            beforeLookup?.invoke()
            lookups += name
            return supportLookups && name in data
        }
        override fun read(name: String) = data.getValue(name).copyOf().also { reads += name }
        override fun write(name: String, bytes: ByteArray) {
            check(name !in data)
            writes++
            if (writes == failAt) { data[name] = bytes.copyOf(bytes.size / 2); throw IOException("power loss") }
            data[name] = bytes.copyOf()
        }
        override fun delete(name: String) { error("Physical deletion must remain disabled") }
    }

    @Test fun warmPublicationProbesSharedDependenciesAndRepairsMissingObjects() {
        val store = ImmutableNoteStore(temp.newFolder())
        val root = store.create(NoteInfo(UUID.randomUUID().toString(), "Small note", 0, 0))
        val remote = Memory()
        val transport = ImmutableNoteTransport(store, remote)
        transport.publishAll(listOf(root))
        assertEquals(1, remote.inventories)
        assertTrue(remote.lookups.isEmpty())

        val next = store.saveThumbnail(root, byteArrayOf(1))
        transport.publishAll(listOf(next))
        assertEquals(1, remote.inventories)
        val originalRootBody = remote.data.keys.single { it.startsWith("object-${root.id.removePrefix("o-")}-") }
        val originalSeal = originalRootBody.replaceFirst("object-", "seal-")
        assertTrue(originalRootBody in remote.lookups)
        assertTrue(originalSeal in remote.lookups)

        remote.data.remove(originalRootBody)
        val latest = store.saveThumbnail(next, byteArrayOf(2))
        transport.publishAll(listOf(latest))
        assertEquals(2, remote.inventories)
        val repairedRootBody = remote.data.keys.single { it.startsWith("object-${root.id.removePrefix("o-")}-") }
        assertNotEquals(originalRootBody, repairedRootBody)
        transport.verifyRemote(latest)
        assertEquals(3, remote.inventories)
    }

    @Test fun unavailableLookupsAndInterruptedPublicationUseFreshInventory() {
        val store = ImmutableNoteStore(temp.newFolder())
        val root = store.create(NoteInfo(UUID.randomUUID().toString(), "Small note", 0, 0))
        val remote = Memory()
        val transport = ImmutableNoteTransport(store, remote)
        transport.publishAll(listOf(root))
        remote.supportLookups = false
        transport.publishAll(listOf(root))
        assertEquals(2, remote.inventories)

        remote.supportLookups = true
        remote.failAt = remote.writes + 1
        val next = store.saveThumbnail(root, byteArrayOf(1))
        assertThrows(IOException::class.java) { transport.publishAll(listOf(next)) }
        assertEquals(2, remote.inventories)
        transport.publishAll(listOf(next))
        assertEquals(3, remote.inventories)

        val restarted = ImmutableNoteTransport(ImmutableNoteStore(store.directory), remote)
        restarted.publishAll(listOf(next))
        assertEquals(4, remote.inventories)
        assertEquals(next.id, restarted.heads(root.info.id).single().id)
    }

    @Test fun freshReceiveDiscoversAnotherWritersCommitAfterWarmPublication() {
        val store = ImmutableNoteStore(temp.newFolder())
        val root = store.create(NoteInfo(UUID.randomUUID().toString(), "Local note", 0, 0))
        val remote = Memory()
        val transport = ImmutableNoteTransport(store, remote)
        transport.publishAll(listOf(root))

        val other = ImmutableNoteStore(temp.newFolder())
        val external = other.create(NoteInfo(UUID.randomUUID().toString(), "External note", 0, 0))
        ImmutableNoteTransport(other, remote).publish(external)
        val listings = remote.inventories
        transport.publishAll(listOf(root))
        assertEquals(listings, remote.inventories)
        assertEquals(setOf(root.info.id, external.info.id), transport.withInventorySnapshot { transport.noteIds() })
        assertEquals(listings + 1, remote.inventories)
    }

    @Test fun inventoryRefreshReplacesRemovedAdvertisementsEvenWhenTheCountStaysTheSame() {
        val source = ImmutableNoteStore(temp.newFolder())
        val first = source.create(NoteInfo(UUID.randomUUID().toString(), "First", 0, 0))
        val second = source.create(NoteInfo(UUID.randomUUID().toString(), "Second", 0, 0))
        val remote = Memory()
        ImmutableNoteTransport(source, remote).publishAll(listOf(first, second))
        val firstName = remote.data.keys.single { it.startsWith("commit-${first.info.id}-") }
        val secondName = remote.data.keys.single { it.startsWith("commit-${second.info.id}-") }
        val secondBytes = checkNotNull(remote.data.remove(secondName))
        val receiver = ImmutableNoteTransport(ImmutableNoteStore(temp.newFolder()), remote)
        assertEquals(setOf(first.info.id), receiver.noteIds())

        remote.data.remove(firstName)
        remote.data[secondName] = secondBytes
        receiver.withInventorySnapshot {
            assertEquals(setOf(second.info.id), receiver.noteIds())
            assertTrue(receiver.heads(first.info.id).isEmpty())
            assertEquals(second.id, receiver.heads(second.info.id).single().id)
        }
    }

    @Test fun receiveReusesAPublicationCheckOnlyWithinTheSameInventoryPass() {
        val store = ImmutableNoteStore(temp.newFolder())
        val root = store.create(NoteInfo(UUID.randomUUID().toString(), "Local note", 0, 0))
        val remote = Memory()
        val transport = ImmutableNoteTransport(store, remote)
        transport.publishAll(listOf(root))
        val advertisement = remote.data.keys.single { it.startsWith("commit-") }
        remote.reads.clear()

        transport.withInventorySnapshot {
            transport.publish(root)
            assertEquals(root.id, transport.heads(root.info.id).single().id)
        }
        assertEquals(1, remote.reads.count { it == advertisement })

        remote.data[advertisement] = byteArrayOf(1)
        remote.reads.clear()
        assertTrue(transport.withInventorySnapshot { transport.heads(root.info.id) }.isEmpty())
        assertEquals(1, remote.reads.count { it == advertisement })
    }

    @Test fun concurrentRemoteFetchRefreshesThePublicationInventoryBeforeContinuing() {
        val store = ImmutableNoteStore(temp.newFolder())
        val root = store.create(NoteInfo(UUID.randomUUID().toString(), "Local note", 0, 0))
        val remote = Memory()
        val transport = ImmutableNoteTransport(store, remote)
        transport.publishAll(listOf(root))

        val other = ImmutableNoteStore(temp.newFolder())
        val external = other.create(NoteInfo(UUID.randomUUID().toString(), "External note", 0, 0))
        ImmutableNoteTransport(other, remote).publish(external)
        val initialListings = remote.inventories
        val reader = Executors.newSingleThreadExecutor()
        try {
            remote.beforeLookup = {
                remote.beforeLookup = null
                reader.submit<String> { store.openObject(external.id).use(ContentHash::digest) }.get(10, TimeUnit.SECONDS)
            }
            transport.publishAll(listOf(store.saveThumbnail(root, byteArrayOf(1))))
            assertEquals(initialListings + 2, remote.inventories)
            assertEquals(external.id, store.root(external.id).id)
        } finally { reader.shutdownNow() }
    }

    @Test fun largePublicationClosureFallsBackBeforeOpeningIndividualDocuments() {
        val store = ImmutableNoteStore(temp.newFolder())
        var root = store.create(NoteInfo(UUID.randomUUID().toString(), "Note history", 0, 0))
        repeat(40) { root = store.saveThumbnail(root, byteArrayOf(it.toByte())) }
        val remote = Memory()
        val transport = ImmutableNoteTransport(store, remote)
        transport.publishAll(listOf(root))
        transport.publishAll(listOf(root))
        assertEquals(2, remote.inventories)
        assertTrue(remote.lookups.isEmpty())
    }

    @Test fun syncValidatesReferencedSealsAndSkipsUnrelatedObjects() {
        val store = ImmutableNoteStore(temp.newFolder())
        val current = store.importNote(source())
        val unrelated = store.put(byteArrayOf(4, 5, 6))
        val remote = Memory()
        ImmutableNoteTransport(store, remote).publish(current)
        val suffix = "${unrelated.removePrefix("o-")}-${UUID.randomUUID()}"
        remote.data["object-$suffix"] = byteArrayOf(4, 5, 6)
        val unusedSeal = "seal-$suffix"
        remote.data[unusedSeal] = unrelated.removePrefix("o-").toByteArray()
        val receiver = ImmutableNoteTransport(ImmutableNoteStore(temp.newFolder()), remote)
        remote.reads.clear()
        receiver.withInventorySnapshot {
            assertEquals(listOf(current.id), receiver.heads(current.info.id).map { it.id })
        }
        assertTrue(remote.reads.any { it.startsWith("seal-") })
        assertFalse(unusedSeal in remote.reads)
        val originalSeal = remote.data.keys.first { it.startsWith("seal-${current.id.removePrefix("o-")}-") }
        val alternateSuffix = "${current.id.removePrefix("o-")}-${UUID.randomUUID()}"
        remote.data["object-$alternateSuffix"] = remote.data.getValue(originalSeal.replace("seal-", "object-"))
        remote.data["seal-$alternateSuffix"] = remote.data.getValue(originalSeal)
        remote.data.remove(originalSeal)
        assertEquals(listOf(current.id), receiver.heads(current.info.id).map { it.id })
    }
    @Test fun syncBatchListsOnceAndSeesItsOwnNewCommitsAndObjects() {
        val store = ImmutableNoteStore(temp.newFolder())
        val a = store.importNote(source()); val b = store.importNote(source())
        val remote = Memory(); val transport = ImmutableNoteTransport(store, remote)
        transport.withInventorySnapshot {
            transport.publish(a); transport.publish(b)
            assertEquals(setOf(a.info.id, b.info.id), transport.noteIds())
            assertEquals(a.id, transport.heads(a.info.id).single().id)
            assertEquals(b.id, transport.heads(b.info.id).single().id)
            transport.verifyRemote(a); transport.verifyRemote(b)
            assertEquals(1, remote.inventories)
        }
        transport.noteIds()
        assertEquals(2, remote.inventories)
    }
    @Test fun fetchingHistoriesReadsEveryColdCommitAndOnlyWarmHeads() {
        val source = ImmutableNoteStore(temp.newFolder())
        val remote = Memory()
        val publisher = ImmutableNoteTransport(source, remote)
        val latest = publisher.withInventorySnapshot {
            List(2) { index ->
                var root = source.create(NoteInfo(UUID.randomUUID().toString(), "Note $index", 0, 0))
                repeat(6) { revision ->
                    root = source.saveThumbnail(root, byteArrayOf(revision.toByte()))
                    publisher.publish(root)
                }
                root
            }
        }
        val receiver = ImmutableNoteTransport(ImmutableNoteStore(temp.newFolder()), remote)
        val commits = remote.data.keys.filter { it.startsWith("commit-") }.toSet()
        assertEquals(12, commits.size)
        repeat(2) { pass ->
            remote.reads.clear()
            receiver.withInventorySnapshot {
                assertEquals(latest.map { it.info.id }.toSet(), receiver.noteIds())
                assertEquals(latest.map { it.id }, latest.map { receiver.heads(it.info.id).single().id })
            }
            val reads = remote.reads.filter { it.startsWith("commit-") }
            val expected = if (pass == 0) commits else commits.filter { name -> latest.any { it.id.removePrefix("o-") in name } }.toSet()
            assertEquals("Remote commit reads", expected.size, reads.size)
            assertEquals(expected, reads.toSet())
        }
    }

    @Test fun refreshingCommitIndexFindsAlternateCopiesAndStillChecksRemoteBytes() {
        val source = ImmutableNoteStore(temp.newFolder())
        val initial = source.create(NoteInfo(UUID.randomUUID().toString(), "Remote note", 0, 0))
        val intermediate = source.saveThumbnail(initial, byteArrayOf(3))
        val latest = source.saveThumbnail(intermediate, byteArrayOf(7))
        val remote = Memory()
        val publisher = ImmutableNoteTransport(source, remote)
        publisher.withInventorySnapshot {
            publisher.publish(initial)
            publisher.publish(latest)
        }
        val receiver = ImmutableNoteTransport(ImmutableNoteStore(temp.newFolder()), remote)
        assertEquals(latest.id, receiver.withInventorySnapshot { receiver.heads(latest.info.id).single().id })

        val prefix = "commit-${latest.info.id}-${latest.id.removePrefix("o-")}-"
        val original = remote.data.keys.single { it.startsWith(prefix) }
        val valid = remote.data.getValue(original)
        remote.reads.clear()
        assertEquals(latest.id, receiver.withInventorySnapshot { receiver.heads(latest.info.id).single().id })
        assertEquals(listOf(original), remote.reads.filter { it.startsWith("commit-") })

        val olderCommit = remote.data.keys.single { "-${initial.id.removePrefix("o-")}-" in it && it.startsWith("commit-") }
        remote.data[original] = remote.data.getValue(olderCommit)
        remote.reads.clear()
        assertEquals(initial.id, receiver.withInventorySnapshot { receiver.heads(latest.info.id).single().id })
        assertEquals(listOf(original, olderCommit), remote.reads.filter { it.startsWith("commit-") })

        val alternate = prefix + UUID.randomUUID()
        remote.data[alternate] = valid
        assertEquals(latest.id, receiver.withInventorySnapshot { receiver.heads(latest.info.id).single().id })
        remote.data.remove(alternate)
        assertEquals(initial.id, receiver.withInventorySnapshot { receiver.heads(latest.info.id).single().id })
    }

    @Test fun failedBatchReleasesInventoryAndTornSealsAreStillRejected() {
        val store = ImmutableNoteStore(temp.newFolder()); val root = store.importNote(source())
        val remote = Memory(); val transport = ImmutableNoteTransport(store, remote)
        transport.publish(root)
        assertThrows(IOException::class.java) {
            transport.withInventorySnapshot { throw IOException("interrupted sync") }
        }
        val before = remote.inventories
        transport.noteIds(); assertEquals(before + 1, remote.inventories)
        remote.data.keys.filter { it.startsWith("seal-") }.forEach { remote.data[it] = ByteArray(64) { 0 } }
        val reader = ImmutableNoteTransport(ImmutableNoteStore(temp.newFolder()), remote)
        assertThrows(IOException::class.java) { reader.withInventorySnapshot { reader.heads(root.info.id) } }
    }


    @Test fun partialEditAndDeletionRetainUnreadReferencesAndNeverReadTheirBodies() {
        val original = source(); val store = ImmutableNoteStore(temp.newFolder())
        val initial = store.importNote(original); store.install(initial)
        val old = original.index().manifest
        val missingPack = store.find(initial, setOf(3)).getValue(3).body.objectId
        val bodyFile = File(store.directory, "objects/$missingPack"); assertTrue(bodyFile.delete())
        store.fetch = { error("Unread body was fetched during editing") }
        val moved = StrokeRef(1, UUID.randomUUID().toString())
        val edited = store.edit(initial, initial.info, 4, setOf(1, 2), listOf(moved to (StrokePlacement(6000f, 6000f, 6020f) to byteArrayOf(8))))
        store.install(edited, validate = false)
        assertEquals(2, edited.count)
        assertEquals(listOf(1L), store.visible(edited, 6000f, 6100f, emptySet()).map { it.first.id })
        assertEquals(old.strokes[2], store.manifest(edited).strokes.first { it.id == 3L })
        assertFalse(store.pending(edited, 10000f, 11000f, emptySet()))
        assertEquals(3, store.root(initial.id).count)
    }
    @Test fun coldVisibleReadFetchesOnlyItsSpatialPack() {
        val original = source(); val store = ImmutableNoteStore(temp.newFolder()); val root = store.importNote(original); store.install(root)
        val packs = root.pages.flatMap(store::rows).map { it.body.objectId }.distinct()
        val saved = packs.associateWith { File(store.directory, "objects/$it").readBytes() }
        packs.forEach { assertTrue(File(store.directory, "objects/$it").delete()) }
        val reads = mutableListOf<String>()
        val cold = ImmutableNoteStore(store.directory) { id -> reads += id; saved.getValue(id).inputStream() }
        val reopened = cold.current(root.info.id)!!
        assertEquals(3, cold.manifest(reopened).strokes.size); assertTrue(reads.isEmpty())
        assertEquals(listOf(1L), cold.visible(reopened, 0f, 500f, emptySet()).map { it.first.id })
        assertEquals(1, reads.size)
    }
    @Test fun everyInterruptedUploadCanBeRetriedWithoutDeletingOrOverwritingAnything() {
        val original = source(); val store = ImmutableNoteStore(temp.newFolder()); val root = store.importNote(original)
        val successful = Memory(); ImmutableNoteTransport(store, successful).publish(root)
        for (boundary in 1..successful.writes) {
            val remote = Memory().also { it.failAt = boundary }
            assertThrows(IOException::class.java) { ImmutableNoteTransport(store, remote).publish(root) }
            remote.failAt = Int.MAX_VALUE
            val resumed = ImmutableNoteTransport(store, remote); resumed.publish(root)
            val receiver = ImmutableNoteStore(temp.newFolder()); val incoming = ImmutableNoteTransport(receiver, remote).heads(root.info.id).single()
            receiver.install(incoming); assertEquals(root.id, receiver.current(root.info.id)!!.id)
        }
    }
    @Test fun incompleteIncomingCommitCannotReplacePreviouslyInstalledState() {
        val store = ImmutableNoteStore(temp.newFolder()); val root = store.importNote(source()); store.install(root)
        val remote = Memory(); ImmutableNoteTransport(store, remote).publish(root)
        val receiver = ImmutableNoteStore(temp.newFolder()); val download = ImmutableNoteTransport(receiver, remote)
        receiver.install(download.heads(root.info.id).single())
        val updated = store.edit(root, root.info.copy(title = "changed"), root.nextId, emptySet(), emptyList())
        ImmutableNoteTransport(store, remote).publish(updated)
        store.objectBytes(updated.id).inputStream().use { receiver.importObject(updated.id, it) }
        val removed = remote.data.keys.first { it.startsWith("seal-") && it.contains(updated.id.removePrefix("o-")) }
        remote.data.remove(removed)
        assertThrows(IOException::class.java) { download.heads(root.info.id) }
        assertEquals(root.id, receiver.current(root.info.id)!!.id)
    }

    @Test fun matchingCommitHashDoesNotAcceptAnInvalidRootOrReplaceADamagedLocalObject() {
        val source = ImmutableNoteStore(temp.newFolder())
        val initial = source.create(NoteInfo(UUID.randomUUID().toString(), "Remote note", 0, 0))
        val remote = Memory()
        val writer = ImmutableNoteTransport(source, remote)
        writer.publish(initial)
        val receiver = ImmutableNoteStore(temp.newFolder())
        val reader = ImmutableNoteTransport(receiver, remote)
        receiver.install(reader.heads(initial.info.id).single(), validate = false)

        val malformed = """{"format":3,"minReader":3,"minWriter":3,"kind":"page"}""".toByteArray()
        val malformedHash = ContentHash.digest(malformed)
        val advertisement = "commit-${initial.info.id}-$malformedHash-${UUID.randomUUID()}"
        remote.data[advertisement] = malformed
        assertThrows(IllegalArgumentException::class.java) { reader.heads(initial.info.id) }
        assertFalse(File(receiver.directory, "objects/o-$malformedHash").exists())
        remote.data.remove(advertisement)

        val latest = source.saveThumbnail(initial, byteArrayOf(5))
        writer.publish(latest)
        val local = File(receiver.directory, "objects/${latest.id}")
        val damaged = byteArrayOf(0)
        local.writeBytes(damaged)
        assertThrows(IllegalArgumentException::class.java) { reader.heads(initial.info.id) }
        assertArrayEquals(damaged, local.readBytes())
        assertEquals(initial.id, receiver.current(initial.info.id)?.id)
    }

    @Test fun publishingAfterASealDisappearsRestoresPreviouslyPublishedDependencies() {
        val store = ImmutableNoteStore(temp.newFolder())
        val root = store.importNote(source())
        val remote = Memory()
        val writer = ImmutableNoteTransport(store, remote)
        writer.publish(root)

        val body = store.find(root, setOf(1)).getValue(1).body.objectId.removePrefix("o-")
        val seal = remote.data.keys.single { it.startsWith("seal-$body-") }
        remote.data.remove(seal)

        val next = store.edit(root, root.info.copy(title = "updated"), root.nextId, emptySet(), emptyList())
        writer.withInventorySnapshot { writer.publish(next) }
        val reader = ImmutableNoteTransport(ImmutableNoteStore(temp.newFolder()), remote)
        assertEquals(next.id, reader.heads(root.info.id).single().id)
        reader.verifyRemote(next)
    }
    @Test fun concurrentMovesRetainBothHeadsRegardlessOfArrivalOrder() {
        val store = ImmutableNoteStore(temp.newFolder()); val root = store.importNote(source()); store.install(root)
        fun move(y: Float): ImmutableNoteStore.Root {
            val ref = StrokeRef(1, UUID.randomUUID().toString())
            return store.edit(root, root.info, root.nextId, setOf(1), listOf(ref to (StrokePlacement(y, y, y + 10) to byteArrayOf(y.toInt().toByte()))))
        }
        val a = move(5000f); val b = move(6000f)
        val remote = Memory(); val transport = ImmutableNoteTransport(store, remote)
        transport.publish(b); transport.publish(root); transport.publish(a)
        remote.reads.clear()
        assertEquals(setOf(a.id, b.id), transport.heads(root.info.id).map { it.id }.toSet())
        assertEquals(2, remote.reads.count { it.startsWith("commit-") })
        assertEquals(root.id, store.current(root.info.id)!!.id)
        val resolved = store.resolve(a, listOf(a.id, b.id)); transport.publish(resolved)
        assertEquals(listOf(resolved.id), transport.heads(root.info.id).map { it.id })
    }
    @Test fun unpublishedIntermediateCommitsAndPreviewsDoNotCreateFalseBranches() {
        val store = ImmutableNoteStore(temp.newFolder()); val root = store.importNote(source()); store.install(root)
        val remote = Memory(); val transport = ImmutableNoteTransport(store, remote); transport.publish(root)
        val intermediate = store.edit(root, root.info.copy(title = "new title"), root.nextId, emptySet(), emptyList())
        val preview = store.saveThumbnail(intermediate, byteArrayOf(1, 2, 3))
        transport.publish(preview)
        assertEquals(listOf(preview.id), transport.heads(root.info.id).map { it.id })
    }
    @Test fun independentBackupRestoresCurrentEditsAndDeletionTombstones() {
        val source = source(); val store = ImmutableNoteStore(temp.newFolder()); val root = store.importNote(source); store.install(root)
        val removed = store.remove(root); store.install(removed)
        val backup = ImmutableNoteStore(temp.newFolder()); val migration = Format3Storage(temp.newFolder())
        migration.backup(store, backup)
        // Restoration must not read any object from the original repository or its cache.
        store.objectNames().forEach { File(store.directory, "objects/$it").writeBytes(byteArrayOf(0)) }
        val restored = ImmutableNoteStore(temp.newFolder()); migration.restoreBackup(backup, restored)
        assertTrue(restored.current(root.info.id)!!.deleted)
        assertTrue(restored.list().isEmpty())
        assertEquals(3, restored.root(root.id).count)
        val exported = File(temp.newFolder(), "${root.info.id}.misq"); restored.export(removed, exported)
        assertTrue(MisqFile(exported).index().manifest.strokes.isEmpty())
        assertTrue(MisqFile.frontier(MisqFile(exported).index().events).all { it.blob == null })
    }
    @Test fun corruptOrUnsupportedFormatNeverChangesLocalHead() {
        val store = ImmutableNoteStore(temp.newFolder()); val root = store.importNote(source()); store.install(root)
        val value = JSONObject(String(store.objectBytes(root.id), Charsets.UTF_8)).put("minWriter", 4)
        val future = store.put(value.toString().toByteArray(Charsets.UTF_8))
        assertThrows(IllegalArgumentException::class.java) { store.root(future) }
        val body = store.find(root, setOf(1)).getValue(1).body.objectId
        File(store.directory, "objects/$body").writeBytes(byteArrayOf(0))
        assertThrows(Exception::class.java) { store.visible(root, 0f, 500f, emptySet()) }
        assertEquals(root.id, store.current(root.info.id)!!.id)
    }


    @Test fun missingActivatedStoreCannotBeRecreatedAsAnEmptyLibrary() {
        val folder = temp.newFolder(); val migration = Format3Storage(folder)
        val missing = "format3-${UUID.randomUUID()}"
        NoteFiles.atomicWrite(File(folder, ".format3-active"), JSONObject().put("format", 3).put("minWriter", 3).put("directory", missing).toString().toByteArray())
        assertThrows(IllegalStateException::class.java) { migration.open() }
        assertFalse(File(folder, missing).exists())
    }
    @Test fun interruptedHeadReplacementFindsTheBackupAndDoesNotHideTheNote() {
        val store = ImmutableNoteStore(temp.newFolder()); val root = store.importNote(source()); store.install(root)
        val updated = store.edit(root, root.info.copy(title = "newer"), root.nextId, emptySet(), emptyList()); store.install(updated)
        assertTrue(File(store.directory, "heads/${root.info.id}").delete())
        val reopened = ImmutableNoteStore(store.directory)
        assertEquals(root.id, reopened.current(root.info.id)!!.id)
        assertEquals(listOf(root.info.id), reopened.list().map { it.info.id })
        assertTrue(reopened.recovered(root.info.id))
        Format3Library(reopened, temp.newFolder()).saveThumbnail(root.info.id, byteArrayOf(1))
        assertEquals(root.id, reopened.current(root.info.id)!!.id)
        assertTrue(reopened.recovered(root.info.id))
        reopened.install(updated); assertFalse(reopened.recovered(root.info.id))
    }
    @Test fun localSaveVerifiesTheNewPageOnItsFirstReadAndPreservesRowOrder() {
        val store = ImmutableNoteStore(temp.newFolder())
        val library = Format3Library(store, temp.newFolder())
        val note = library.create("Repeated saves", NotePaper(), 1)
        val placement = StrokePlacement(0f, 0f, 20f)
        val refs = (1L..4L).map { StrokeRef(it, UUID.randomUUID().toString()) }
        fun save(strokes: List<StrokeRef>) {
            library.save(note.copy(strokes = strokes, nextId = strokes.maxOf { it.id } + 1), strokes.associate { it.storageId to placement },
                strokes.map { it.id }.toSet()) { byteArrayOf(7) }
        }

        save(refs.take(2).reversed())
        val first = checkNotNull(store.current(note.info.id))
        val objectFile = File(store.directory, "objects/${first.pages.single().objectId}")
        val original = objectFile.readBytes()
        objectFile.writeBytes(original.copyOf().also { it[0] = 0 })
        assertThrows(IllegalArgumentException::class.java) { save(refs.drop(2).reversed()) }
        assertEquals(first.id, store.current(note.info.id)!!.id)
        objectFile.writeBytes(original)

        save(refs.drop(2).reversed())
        assertEquals(refs, library.manifest(note.info.id).strokes.toList())
        val reopened = ImmutableNoteStore(store.directory)
        val durable = checkNotNull(reopened.current(note.info.id))
        assertEquals(refs, reopened.manifest(durable).strokes.toList())
        reopened.verify(durable)

        val signedZero = StrokeRef(5, UUID.randomUUID().toString())
        library.save(note.copy(strokes = listOf(signedZero), nextId = 6),
            mapOf(signedZero.storageId to StrokePlacement(-0.0f, 0f, 20f)), setOf(signedZero.id)) { byteArrayOf(7) }
        val signedRoot = checkNotNull(store.current(note.info.id))
        assertEquals(reopened.find(signedRoot, setOf(signedZero.id)), store.find(signedRoot, setOf(signedZero.id), appending = true))
    }
    @Test fun staleMergeExportIsRejectedAndTheLatestDurableEditsRemain() {
        val store = ImmutableNoteStore(temp.newFolder()); val root = store.importNote(source()); store.install(root)
        val folder = temp.newFolder(); val library = Format3Library(store, folder)
        library.export(root.info.id, File(folder, "${root.info.id}.misq")); library.requireCurrentExport(root.info.id)
        library.rename(root.info.id, "newer title")
        val latest = store.current(root.info.id)!!.id
        library.saveThumbnail(root.info.id, byteArrayOf(1), expectedRevision = root.id)
        assertEquals(latest, store.current(root.info.id)!!.id)
        assertThrows(IllegalStateException::class.java) { library.requireCurrentExport(root.info.id) }
        assertEquals("newer title", library.manifest(root.info.id).info.title)
    }
    @Test fun clonedDevicesMayAllocateTheSameNumericIdWithoutLosingEitherEntity() {
        val store = ImmutableNoteStore(temp.newFolder()); val root = store.importNote(source()); store.install(root)
        fun append(value: Int): ImmutableNoteStore.Root {
            val ref = StrokeRef(4, UUID.randomUUID().toString())
            return store.edit(root, root.info, 5, emptySet(), listOf(ref to (StrokePlacement(100f, 100f, 110f) to byteArrayOf(value.toByte()))))
        }
        val a = append(1); val b = append(2)
        val folder = temp.newFolder(); val first = File(folder, "${root.info.id}.misq"); val second = File(folder, "other.tmp")
        store.export(a, first); store.export(b, second)
        val left = MisqFile(first); val right = MisqFile(second)
        val combined = MisqFile.merge(null, left, right).copy(placements = left.index().placements + right.index().placements)
        left.rewrite(combined, right)
        val resolved = store.importNote(left, listOf(a.id, b.id)); store.verify(resolved)
        assertEquals(5, resolved.count)
        assertEquals(5, store.manifest(resolved).strokes.map { it.id }.distinct().size)
        assertTrue(store.history(resolved).first.mapNotNull { it.blob }.toSet().containsAll(listOf(store.manifest(a).strokes.last { it.id == 4L }.storageId, store.manifest(b).strokes.last { it.id == 4L }.storageId)))
    }
    @Test fun deleteUndoAndRedoPreserveEntityCausalityEvenWhenTheSameBodyIsRepacked() {
        val store = ImmutableNoteStore(temp.newFolder()); val root = store.importNote(source()); store.install(root)
        val a = StrokeRef(4, UUID.randomUUID().toString()); val b = StrokeRef(5, UUID.randomUUID().toString())
        val p = StrokePlacement(100f, 100f, 120f)
        val info = root.info.copy(updatedAt = 1000)
        val appended = store.edit(root, info, 6, emptySet(), listOf(a to (p to byteArrayOf(4)), b to (p to byteArrayOf(5))))
        val removed = store.edit(appended, info, 6, setOf(4), emptyList())
        val restored = store.edit(removed, info, 6, setOf(4), listOf(a to (p to byteArrayOf(4))))
        store.verify(restored)
        val entity = store.find(restored, setOf(4)).getValue(4).entity
        val events = store.history(restored).first.filter { it.entity == entity }
        assertEquals(listOf(0L, 0L, 0L), events.map { it.at })
        assertEquals(info.updatedAt, restored.info.updatedAt)
        val frontier = MisqFile.frontier(events)
        assertEquals(1, frontier.size); assertEquals(a.storageId, frontier.single().blob)
        assertEquals(5, restored.count)
        assertTrue(restored.tombstones.isEmpty())
    }
    @Test fun incompleteIndependentBackupCannotBeRestored() {
        val store = ImmutableNoteStore(temp.newFolder()); val root = store.importNote(source()); store.install(root)
        val migration = Format3Storage(temp.newFolder()); val backup = ImmutableNoteStore(temp.newFolder()); var boundaries = 0
        assertThrows(IOException::class.java) { migration.backup(store, backup) { if (++boundaries == 3) throw IOException("full disk") } }
        assertThrows(IOException::class.java) { migration.restoreBackup(backup, ImmutableNoteStore(temp.newFolder())) }
        assertEquals(root.id, store.current(root.info.id)!!.id)
    }
    @Test fun initialReadAndOneStrokeSaveAreBoundedBySpatialPagesRatherThanWholeNotebook() {
        val files = MisqTestFiles(temp.newFolder()); val empty = files.create("large")
        val refs = (1L..4096L).map { StrokeRef(it, UUID.randomUUID().toString()) }
        val placements = refs.associate { ref -> val y = ((ref.id - 1) / 64) * 10000f; ref.storageId to StrokePlacement(y, y, y + 20) }
        files.save(empty.copy(strokes = refs, nextId = 4097), placements) { ByteArray(1024) { 7 } }
        val source = files.document(empty.info.id); val store = ImmutableNoteStore(temp.newFolder()); val root = store.importNote(source)
        var bytes = 0L; var objects = 0
        val cold = ImmutableNoteStore(temp.newFolder()) { id ->
            objects++
            object : java.io.FilterInputStream(store.openObject(id)) {
                override fun read(): Int = super.read().also { if (it >= 0) bytes++ }
                override fun read(buffer: ByteArray, off: Int, len: Int): Int = `in`.read(buffer, off, len).also { if (it > 0) bytes += it }
            }
        }
        cold.install(root, validate = false)
        val opened = cold.current(root.info.id)!!
        assertEquals(4096, cold.manifest(opened).strokes.size)
        assertEquals(64, cold.visible(opened, 0f, 500f, emptySet()).size)
        assertTrue(bytes < source.file.length() / 8); assertEquals(3, objects)
        println("FORMAT3_COLD baselineBytes=${source.file.length()} initialBytes=$bytes initialObjects=$objects strokes=4096")
        val before = cold.objectNames()
        val ref = refs.first().copy(storageId = UUID.randomUUID().toString())
        val changed = cold.edit(opened, opened.info, opened.nextId, setOf(1), listOf(ref to (placements.getValue(refs.first().storageId) to ByteArray(1024) { 8 })))
        cold.install(changed, validate = false)
        val added = cold.objectNames() - before
        val savedBytes = added.sumOf { File(cold.directory, "objects/$it").length() }
        assertTrue(savedBytes < source.file.length() / 8)
        println("FORMAT3_EDIT writtenAndFetchedBytes=$savedBytes newObjects=${added.size}")
    }

    @Test fun infiniteRangeVisibleReadReturnsMatchingPagesWithoutNaNSort() {
        val files = MisqTestFiles(temp.newFolder()); val empty = files.create("infinite")
        val refs = (1L..192L).map { StrokeRef(it, UUID.randomUUID().toString()) }
        val placements = refs.associate { ref -> val y = ((ref.id - 1) / 64) * 5000f; ref.storageId to StrokePlacement(y, y, y + 20) }
        files.save(empty.copy(strokes = refs, nextId = 193), placements) { byteArrayOf(1, 2, 3) }
        val store = ImmutableNoteStore(temp.newFolder())
        val root = store.importNote(files.document(empty.info.id))
        store.install(root)
        val all = store.verifiedVisible(root, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, emptySet(), {})
        assertEquals((1L..192L).toList(), all.map { it.ref.id })
        val lower = store.verifiedVisible(root, 4000f, Float.POSITIVE_INFINITY, emptySet(), {})
        assertEquals((65L..192L).toList(), lower.map { it.ref.id })
        assertTrue(store.pending(root, 9000f, Float.POSITIVE_INFINITY, (1L..128L).toSet()))
        assertFalse(store.pending(root, 12000f, Float.POSITIVE_INFINITY, emptySet()))
    }
}
