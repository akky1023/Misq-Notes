package jp.handwriting.note.storage

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StorageCompressionTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun fakeInkStroke(brushSeed: Int, payloadBytes: ByteArray): ByteArray =
        ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { out ->
                out.writeInt(0x484E5331) // INK_HEADER (HNS1)
                out.writeInt(6) // version 6 (spline with tangents)
                out.writeInt(8) // kind 8
                // PressureCurveCodec type 4 (spline with 10 control points + tangents = ~212 bytes header)
                out.writeInt(4)
                out.writeInt(20)
                out.writeInt(10)
                repeat(10) { i -> out.writeInt(i * 10); out.writeInt(i * 10 + brushSeed) }
                repeat(10) { i -> out.writeFloat(i * 0.1f); out.writeFloat(0.25f); out.writeFloat(0.25f) }
                out.writeInt(0xFF112233.toInt() + brushSeed) // color
                out.writeFloat(4.5f) // size
                out.writeFloat(0.1f) // epsilon
                out.writeInt(payloadBytes.size)
                out.write(payloadBytes)
            }
        }.toByteArray()

    @Test fun deduplicatesBrushHeadersInStrokePacksAndCompressesLargeMetadataLosslessly() {
        val store = ImmutableNoteStore(temporary.newFolder("store"))
        val base = store.create(NoteInfo(UUID.randomUUID().toString(), "Compression Test", 1L, 1L))
        val strokeCount = 120
        val expected = LinkedHashMap<StrokeRef, ByteArray>()
        val entries = (1..strokeCount).map { i ->
            val ref = StrokeRef(i.toLong(), UUID.randomUUID().toString())
            val payload = ByteArray(180) { j -> ((i * 31 + j * 17) and 0xFF).toByte() }
            val bytes = fakeInkStroke(brushSeed = i % 2, payloadBytes = payload)
            expected[ref] = bytes
            val y = i * 5f
            ref to (StrokePlacement(y, y, y + 4f) to bytes)
        }

        val updated = store.edit(base, base.info, (strokeCount + 1).toLong(), emptySet(), entries)
        store.install(updated)

        // Verify page metadata object was compressed with MSJZ and shrank substantially.
        val pageId = updated.pages.first().objectId
        val pageBytes = File(store.directory, "objects/$pageId").readBytes()
        assertEquals(0x4D534A5A, ByteBuffer.wrap(pageBytes, 0, 4).int)
        // 120 rows of uncompressed page JSON is ~36 KB; deflate shrinks it to well under half.
        assertTrue("Compressed page (${pageBytes.size} B) should be compact", pageBytes.size < 20_000)

        // Verify stroke body pack used MSP4 dictionary encoding and saved brush header bytes.
        val rows = store.rows(updated.pages.first())
        val packObjectId = rows.first().body.objectId
        val packFile = File(store.directory, "objects/$packObjectId")
        val rawTotal = expected.values.sumOf { it.size }
        val packHeader = packFile.inputStream().use { input ->
            ByteArray(4).also { check(input.read(it) == 4) }
        }
        assertEquals(0x4D535034, ByteBuffer.wrap(packHeader).int)
        assertTrue(
            "Dictionary pack (${packFile.length()} B) should be substantially smaller than raw strokes ($rawTotal B)",
            packFile.length() < rawTotal * 70 / 100,
        )

        // Verify bit-for-bit lossless restoration both via full scan and indexed skip read.
        val reloaded = ImmutableNoteStore(store.directory)
        val restoredAll = reloaded.read(updated, expected.keys.toList()).toMap()
        assertEquals(expected.size, restoredAll.size)
        for ((ref, bytes) in expected) {
            assertArrayEquals(bytes, restoredAll.getValue(ref))
        }
        val subset = listOf(expected.keys.first(), expected.keys.last())
        val restoredSubset = reloaded.read(updated, subset).toMap()
        for (ref in subset) {
            assertArrayEquals(expected.getValue(ref), restoredSubset.getValue(ref))
        }
        reloaded.verify(updated)
        assertTrue(reloaded.dependencies(pageId).contains(packObjectId))
    }

    @Test fun squashesEditSessionContainingDictionaryEncodedStrokePacks() {
        val store = ImmutableNoteStore(temporary.newFolder("squash-store"))
        val base = store.create(NoteInfo(UUID.randomUUID().toString(), "Squash V2 Test", 1L, 1L))
        val expected = LinkedHashMap<StrokeRef, ByteArray>()
        val entries = (1..6).map { i ->
            val ref = StrokeRef(i.toLong(), UUID.randomUUID().toString())
            val payload = ByteArray(120) { j -> ((i * 19 + j * 13) and 0xFF).toByte() }
            val bytes = fakeInkStroke(brushSeed = 1, payloadBytes = payload)
            expected[ref] = bytes
            val y = i * 5f
            ref to (StrokePlacement(y, y, y + 4f) to bytes)
        }

        // All strokes in the V2 pack survive -> squash reuses the V2 pack directly.
        val draftAll = store.edit(base, base.info, 7L, emptySet(), entries)
        val packId = store.rows(draftAll.pages.first()).first().body.objectId
        val magic = File(store.directory, "objects/$packId").inputStream().use { input ->
            ByteBuffer.wrap(ByteArray(4).also { check(input.read(it) == 4) }).int
        }
        assertEquals(0x4D535034, magic)

        val squashedAll = store.squashEditSession(base, draftAll)
        store.verify(squashedAll)
        val restoredAll = store.read(squashedAll, expected.keys.toList()).toMap()
        assertEquals(expected.size, restoredAll.size)
        for ((ref, bytes) in expected) {
            assertArrayEquals(bytes, restoredAll.getValue(ref))
        }

        // Some strokes in the V2 pack are deleted in the same session -> squash repacks survivors.
        val deletedIds = setOf(1L, 2L)
        val draftSubset = store.edit(draftAll, draftAll.info, 7L, deletedIds, emptyList())
        val squashedSubset = store.squashEditSession(base, draftSubset)
        store.verify(squashedSubset)
        val surviving = expected.filterKeys { it.id !in deletedIds }
        val restoredSubset = store.read(squashedSubset, surviving.keys.toList()).toMap()
        assertEquals(surviving.size, restoredSubset.size)
        for ((ref, bytes) in surviving) {
            assertArrayEquals(bytes, restoredSubset.getValue(ref))
        }
    }
}
