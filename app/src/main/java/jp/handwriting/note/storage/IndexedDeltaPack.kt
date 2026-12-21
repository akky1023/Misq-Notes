package jp.handwriting.note.storage

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/** Binary envelope for a bounded set of immutable Format 3 objects. */
internal object IndexedDeltaPack {
    data class Address(val digest: String, val indexDigest: String)
    data class Entry(val id: String, val size: Int)
    data class Index(val previous: Address?, val entries: List<Entry>)
    data class Written(val address: Address, val index: Index)

    /** Writes the canonical index and payloads without closing the caller's destination. */
    fun write(
        output: OutputStream,
        index: Index,
        open: (Entry) -> InputStream,
        checkpoint: () -> Unit = {},
        compressed: Boolean = false,
    ): Written {
        val ordered = canonical(index)
        val digest = sha256()
        val packed = DigestOutputStream(output, digest)
        val version = if (compressed) VERSION_COMPRESSED else VERSION
        val indexDigest = writeCanonicalIndex(packed, ordered, version)
        val buffer = ByteArray(BUFFER_BYTES)
        if (compressed) {
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
            try {
                val compressedOut = object : DeflaterOutputStream(packed, deflater, BUFFER_BYTES) {
                    override fun close() { finish() }
                }
                for (entry in ordered.entries) {
                    checkpoint()
                    open(entry).use { input ->
                        copyObject(input, compressedOut, entry, buffer, checkpoint)
                        if (input.read() != -1) throw IOException("Object exceeds indexed size: ${entry.id}")
                    }
                }
                compressedOut.finish()
            } finally {
                deflater.end()
            }
        } else {
            for (entry in ordered.entries) {
                checkpoint()
                open(entry).use { input ->
                    copyObject(input, packed, entry, buffer, checkpoint)
                    if (input.read() != -1) throw IOException("Object exceeds indexed size: ${entry.id}")
                }
            }
        }
        packed.flush()
        return Written(Address(ContentHash.hex(digest.digest()), indexDigest), ordered)
    }

    /** The same compact index can be embedded in a commit receipt without copying payloads. */
    fun writeIndex(output: OutputStream, index: Index, compressed: Boolean = false): String =
        writeCanonicalIndex(output, canonical(index), if (compressed) VERSION_COMPRESSED else VERSION)

    /** Reads and authenticates only the index, leaving the input positioned at the next field. */
    fun readIndex(input: InputStream, expectedDigest: String): Index = readIndexWithVersion(input, expectedDigest).first

    private fun readIndexWithVersion(input: InputStream, expectedDigest: String): Pair<Index, Int> {
        require(expectedDigest.matches(HASH))
        val digest = sha256()
        val data = DataInputStream(DigestInputStream(input, digest))
        if (data.readInt() != MAGIC) throw IOException("Unsupported delta pack")
        val version = data.readUnsignedByte()
        if (version != VERSION && version != VERSION_COMPRESSED) throw IOException("Unsupported delta pack")
        val flags = data.readUnsignedByte()
        if (flags !in 0..1) throw IOException("Unsupported delta pack flags")
        val count = data.readUnsignedShort()
        if (count !in 1..MAX_ENTRIES) throw IOException("Invalid delta pack entry count")
        val rawDigest = ByteArray(DIGEST_BYTES)
        fun nextHash(): String {
            data.readFully(rawDigest)
            return ContentHash.hex(rawDigest)
        }
        val previous = if (flags == 1) Address(nextHash(), nextHash()) else null
        var lastId = ""
        var total = 0L
        val entries = List(count) {
            val id = "o-${nextHash()}"
            val size = data.readInt()
            total += size
            if (id <= lastId || size !in 0..MAX_OBJECT_BYTES || total > MAX_PAYLOAD_BYTES) {
                throw IOException("Invalid delta pack entry: $id")
            }
            lastId = id
            Entry(id, size)
        }
        if (ContentHash.hex(digest.digest()) != expectedDigest) throw IOException("Damaged delta pack index")
        return Index(previous, entries) to version
    }

    /** Closes each supplied staging stream. The caller can publish staged data after this returns. */
    fun read(
        input: InputStream,
        expected: Address,
        stagingOutput: (Entry) -> OutputStream? = { null },
        checkpoint: () -> Unit = {},
    ): Index {
        require(expected.digest.matches(HASH))
        val digest = sha256()
        val packed = DigestInputStream(input, digest)
        val (index, version) = readIndexWithVersion(packed, expected.indexDigest)
        val buffer = ByteArray(BUFFER_BYTES)
        if (version == VERSION_COMPRESSED) {
            val inflater = Inflater(true)
            try {
                val inflated = InflaterInputStream(packed, inflater, BUFFER_BYTES)
                for (entry in index.entries) {
                    checkpoint()
                    stagingOutput(entry).use { output -> copyObject(inflated, output, entry, buffer, checkpoint) }
                }
                if (inflated.read() != -1) throw IOException("Damaged delta pack")
                // Drain any remaining bytes from the underlying compressed stream so digest covers the full file.
                while (packed.read(buffer) >= 0) {
                    if (!inflater.finished()) throw IOException("Damaged delta pack")
                }
                if (!inflater.finished() || inflater.remaining != 0) throw IOException("Damaged delta pack")
            } catch (error: java.util.zip.ZipException) {
                throw IOException("Damaged delta pack", error)
            } finally {
                inflater.end()
            }
        } else {
            for (entry in index.entries) {
                checkpoint()
                stagingOutput(entry).use { output -> copyObject(packed, output, entry, buffer, checkpoint) }
            }
            if (packed.read() != -1) throw IOException("Damaged delta pack")
        }
        if (ContentHash.hex(digest.digest()) != expected.digest) throw IOException("Damaged delta pack")
        return index
    }

    private fun canonical(index: Index): Index {
        require(index.entries.size in 1..MAX_ENTRIES)
        index.previous?.let { require(it.digest.matches(HASH) && it.indexDigest.matches(HASH)) }
        val entries = index.entries.sortedBy(Entry::id)
        var lastId = ""
        var total = 0L
        for (entry in entries) {
            require(entry.id.startsWith("o-") && entry.id.substring(2).matches(HASH) && entry.id > lastId)
            require(entry.size in 0..MAX_OBJECT_BYTES)
            total += entry.size
            require(total <= MAX_PAYLOAD_BYTES)
            lastId = entry.id
        }
        return Index(index.previous, entries)
    }

    private fun writeCanonicalIndex(output: OutputStream, index: Index, version: Int): String {
        val digest = sha256()
        val data = DataOutputStream(DigestOutputStream(output, digest))
        data.writeInt(MAGIC)
        data.writeByte(version)
        data.writeByte(if (index.previous == null) 0 else 1)
        data.writeShort(index.entries.size)
        index.previous?.let { previous ->
            data.write(decodeHash(previous.digest))
            data.write(decodeHash(previous.indexDigest))
        }
        for (entry in index.entries) {
            data.write(decodeHash(entry.id, prefixLength = 2))
            data.writeInt(entry.size)
        }
        return ContentHash.hex(digest.digest())
    }

    private fun copyObject(input: InputStream, output: OutputStream?, entry: Entry, buffer: ByteArray, checkpoint: () -> Unit) {
        val digest = sha256()
        var remaining = entry.size
        while (remaining > 0) {
            checkpoint()
            var count = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (count == 0) {
                val next = input.read()
                if (next < 0) throw EOFException("Truncated delta object: ${entry.id}")
                buffer[0] = next.toByte()
                count = 1
            }
            if (count < 0) throw EOFException("Truncated delta object: ${entry.id}")
            digest.update(buffer, 0, count)
            output?.write(buffer, 0, count)
            remaining -= count
        }
        if (ContentHash.hex(digest.digest()) != entry.id.substring(2)) throw IOException("Damaged delta object: ${entry.id}")
    }

    private fun sha256() = MessageDigest.getInstance("SHA-256")

    private fun decodeHash(hash: String, prefixLength: Int = 0) = ByteArray(DIGEST_BYTES) { index ->
        val digit = prefixLength + index * 2
        ((hash[digit].digitToInt(16) shl 4) or hash[digit + 1].digitToInt(16)).toByte()
    }

    private const val MAGIC = 0x4D534450 // MSDP
    private const val VERSION = 1
    private const val VERSION_COMPRESSED = 2
    private const val DIGEST_BYTES = 32
    private const val BUFFER_BYTES = 8192
    internal const val MAX_ENTRIES = 4096
    internal const val MAX_OBJECT_BYTES = 136 * 1024 * 1024
    internal const val MAX_PAYLOAD_BYTES = 512L * 1024 * 1024
    private val HASH = Regex("[a-f0-9]{64}")
}
