package jp.handwriting.note.storage

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IndexedDeltaPackTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun indexIsCanonicalAndCanBeReadIndependentlyOfThePayload() {
        val bodies = listOf(byteArrayOf(), byteArrayOf(10, 20), byteArrayOf(-1, 2, 3)).associateBy(::objectId)
        val previous = IndexedDeltaPack.Address("0".repeat(64), "1".repeat(64))
        val index = IndexedDeltaPack.Index(previous, bodies.map { (id, bytes) -> IndexedDeltaPack.Entry(id, bytes.size) })
        fun encode(value: IndexedDeltaPack.Index) = ByteArrayOutputStream().let { output ->
            val written = IndexedDeltaPack.write(output, value, { bodies.getValue(it.id).inputStream() })
            written to output.toByteArray()
        }
        val (written, pack) = encode(index)
        val (reversed, second) = encode(index.copy(entries = index.entries.reversed()))
        assertEquals(written, reversed)
        assertArrayEquals(pack, second)
        assertEquals(ContentHash.digest(pack), written.address.digest)
        assertEquals(index.entries.map { it.id }.sorted(), written.index.entries.map { it.id })

        val header = ByteArrayOutputStream()
        assertEquals(written.address.indexDigest, IndexedDeltaPack.writeIndex(header, index))
        assertEquals(8 + 64 + 36 * bodies.size, header.size())
        assertArrayEquals(header.toByteArray(), pack.copyOf(header.size()))
        assertEquals(ContentHash.digest(header.toByteArray()), written.address.indexDigest)
        val stream = pack.inputStream()
        assertEquals(written.index, IndexedDeltaPack.readIndex(stream, written.address.indexDigest))
        assertEquals(bodies.values.sumOf { it.size }, stream.available())

        val extracted = mutableMapOf<String, ByteArrayOutputStream>()
        val received = IndexedDeltaPack.read(pack.inputStream(), written.address, { entry ->
            ByteArrayOutputStream().also { extracted[entry.id] = it }
        })
        assertEquals(written.index, received)
        bodies.forEach { (id, bytes) -> assertArrayEquals(bytes, extracted.getValue(id).toByteArray()) }
    }

    @Test fun largeObjectsStreamInBoundedChunksAndOnlyRequestedObjectsAreExtracted() {
        val size = 2 * 1024 * 1024 + 13
        val generatedId = "o-${GeneratedInput(size).use(ContentHash::digest)}"
        val small = byteArrayOf(3, 1, 4)
        val index = IndexedDeltaPack.Index(null, listOf(
            IndexedDeltaPack.Entry(generatedId, size), IndexedDeltaPack.Entry(objectId(small), small.size),
        ))
        val pack = temporary.newFile()
        val written = pack.outputStream().use { output ->
            IndexedDeltaPack.write(output, index, { entry ->
                if (entry.id == generatedId) GeneratedInput(size) else small.inputStream()
            })
        }
        val extracted = MessageDigest.getInstance("SHA-256")
        val openedSinks = mutableListOf<String>()
        var transferred = 0
        var sinkClosed = false
        pack.inputStream().use { input ->
            IndexedDeltaPack.read(input, written.address, { entry ->
                if (entry.id != generatedId) null else object : OutputStream() {
                    init { openedSinks += entry.id }
                    override fun write(value: Int) = error("Payload must be transferred in chunks")
                    override fun write(bytes: ByteArray, offset: Int, count: Int) {
                        check(count in 1..8192)
                        transferred += count
                        extracted.update(bytes, offset, count)
                    }
                    override fun close() { sinkClosed = true }
                }
            })
        }
        assertEquals(listOf(generatedId), openedSinks)
        assertEquals(size, transferred)
        assertEquals(true, sinkClosed)
        assertEquals(generatedId, "o-${ContentHash.hex(extracted.digest())}")
    }

    @Test fun rejectsTamperingAndTruncationWithThePublishedAddress() {
        val bytes = byteArrayOf(7, 8, 9)
        val entry = IndexedDeltaPack.Entry(objectId(bytes), bytes.size)
        val buffer = ByteArrayOutputStream()
        val written = IndexedDeltaPack.write(buffer, IndexedDeltaPack.Index(null, listOf(entry)), { bytes.inputStream() })
        val pack = buffer.toByteArray()
        assertThrows(IOException::class.java) {
            IndexedDeltaPack.read(pack.copyOf(pack.size - 1).inputStream(), written.address)
        }
        assertThrows(IOException::class.java) {
            IndexedDeltaPack.read((pack + 0.toByte()).inputStream(), written.address)
        }
        assertThrows(IOException::class.java) {
            IndexedDeltaPack.read(pack.copyOf().also { it[it.lastIndex] = 4 }.inputStream(), written.address)
        }
        assertThrows(IOException::class.java) {
            IndexedDeltaPack.read(pack.inputStream(), written.address.copy(digest = "f".repeat(64)))
        }

        val header = pack.copyOf(8 + 36)
        ByteBuffer.wrap(header).putInt(8 + 32, Int.MAX_VALUE)
        assertThrows(IOException::class.java) {
            IndexedDeltaPack.readIndex(header.inputStream(), ContentHash.digest(header))
        }
        assertThrows(IOException::class.java) {
            IndexedDeltaPack.readIndex(pack.inputStream(), "0".repeat(64))
        }
    }

    @Test fun rejectsBadObjectSourcesAndNonUniqueIdsOnWrite() {
        val body = byteArrayOf(1, 2)
        val entry = IndexedDeltaPack.Entry(objectId(body), body.size)
        val index = IndexedDeltaPack.Index(null, listOf(entry))
        for (badSource in listOf(byteArrayOf(1), byteArrayOf(1, 2, 3), byteArrayOf(2, 1))) {
            assertThrows(IOException::class.java) {
                IndexedDeltaPack.write(ByteArrayOutputStream(), index, { badSource.inputStream() })
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            IndexedDeltaPack.write(ByteArrayOutputStream(), index.copy(entries = listOf(entry, entry)), {
                error("Invalid index must fail before opening payloads")
            })
        }
    }

    @Test fun compressedPackReducesMetadataAndRejectsTampering() {
        val json = """{"format":3,"kind":"page","rows":[""" +
            (1..200).joinToString(",") { """{"id":$it,"storage":"00000000-0000-0000-0000-000000000000","object":"o-${"a".repeat(64)}","size":123}""" } + "]}"
        val rawBytes = json.toByteArray(Charsets.UTF_8)
        val entry = IndexedDeltaPack.Entry(objectId(rawBytes), rawBytes.size)
        val index = IndexedDeltaPack.Index(null, listOf(entry))

        val plainOut = ByteArrayOutputStream()
        IndexedDeltaPack.write(plainOut, index, { rawBytes.inputStream() }, compressed = false)
        val compressedOut = ByteArrayOutputStream()
        val written = IndexedDeltaPack.write(compressedOut, index, { rawBytes.inputStream() }, compressed = true)
        val compressedPack = compressedOut.toByteArray()

        assert(compressedPack.size < plainOut.size() / 3) {
            "Expected compressed pack (${compressedPack.size}) to be much smaller than plain (${plainOut.size()})"
        }
        assertEquals(written.index, IndexedDeltaPack.readIndex(compressedPack.inputStream(), written.address.indexDigest))

        val extracted = ByteArrayOutputStream()
        assertEquals(written.index, IndexedDeltaPack.read(compressedPack.inputStream(), written.address, { extracted }))
        assertArrayEquals(rawBytes, extracted.toByteArray())

        assertThrows(IOException::class.java) {
            IndexedDeltaPack.read(compressedPack.copyOf(compressedPack.size - 1).inputStream(), written.address)
        }
        assertThrows(IOException::class.java) {
            IndexedDeltaPack.read((compressedPack + 0.toByte()).inputStream(), written.address)
        }
        assertThrows(IOException::class.java) {
            IndexedDeltaPack.read(
                compressedPack.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }.inputStream(),
                written.address,
            )
        }
    }

    private fun objectId(bytes: ByteArray) = "o-${ContentHash.digest(bytes)}"

    private class GeneratedInput(private val size: Int) : InputStream() {
        private var position = 0

        override fun read(): Int = if (position == size) -1 else (position++ % 251)

        override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
            check(count <= 8192)
            if (position == size) return -1
            val transferred = minOf(count, size - position)
            for (index in offset until offset + transferred) bytes[index] = read().toByte()
            return transferred
        }
    }
}
