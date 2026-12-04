package jp.handwriting.note.editor

import android.graphics.Bitmap
import android.os.Build
import jp.handwriting.note.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.floor

/** One replaceable frame of derived pixels in this app's cache directory. */
internal class ClosedStrokeTileDisk(private val directory: File) {
    private val file = File(directory, "closed-stroke-tiles.bin")

    /** A header match is only a hint to prioritize verifying a possible preview. */
    fun mightHaveFrame(noteId: String): Boolean = try {
        DataInputStream(file.inputStream().buffered()).use { input ->
            input.readInt() == VERSION && input.readInt() == BuildConfig.VERSION_CODE &&
                input.readUTF() == Build.FINGERPRINT && input.readIdentifier() == noteId
        }
    } catch (_: java.io.IOException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }

    suspend fun clear() {
        latestWrite.incrementAndGet()
        withContext(Dispatchers.IO) {
            writes.withLock { runCatching { file.delete() } }
        }
    }

    suspend fun write(frame: StrokeTileCache.ClosedTiles) {
        val generation = latestWrite.incrementAndGet()
        withContext(Dispatchers.IO) {
            writes.withLock {
                if (latestWrite.get() != generation) return@withLock
                val temp = File(directory, "closed-stroke-tiles.pending")
                try {
                    if (frame.strokes.size !in 1..MAX_STROKES || frame.tiles.size !in 1..MAX_TILES) return@withLock
                    val digest = MessageDigest.getInstance("SHA-256")
                    DigestOutputStream(temp.outputStream().buffered(), digest).use { checked ->
                        val out = DataOutputStream(checked)
                        out.writeInt(VERSION)
                        out.writeInt(BuildConfig.VERSION_CODE)
                        out.writeUTF(Build.FINGERPRINT)
                        out.writeIdentifier(frame.noteId); out.writeIdentifier(frame.revision)
                        out.writeFloat(frame.position.zoom); out.writeFloat(frame.position.left); out.writeFloat(frame.position.top)
                        out.writeInt(frame.width); out.writeInt(frame.height); out.writeFloat(frame.resolution)
                        out.writeInt(frame.strokes.size)
                        frame.strokes.forEach { identity ->
                            out.writeLong(identity.id); out.writeIdentifier(identity.storageId)
                        }
                        val identities = frame.strokes.withIndex().associate { it.value to it.index }
                        val pixels = ByteBuffer.allocate(PIXEL_BYTES)
                        out.writeInt(frame.tiles.size)
                        for (tile in frame.tiles) {
                            currentCoroutineContext().ensureActive()
                            require(tile.bitmap.width == TILE_SIZE && tile.bitmap.height == TILE_SIZE &&
                                tile.bitmap.config == Bitmap.Config.ARGB_8888 && tile.bitmap.byteCount == PIXEL_BYTES)
                            require(tile.strokes.size in 1..frame.strokes.size)
                            out.writeInt(tile.x); out.writeInt(tile.y)
                            out.writeInt(tile.strokes.size)
                            tile.strokes.forEach { out.writeInt(identities.getValue(it)) }
                            pixels.clear()
                            tile.bitmap.copyPixelsToBuffer(pixels)
                            out.write(pixels.array())
                        }
                        checked.on(false)
                        out.write(digest.digest())
                    }
                    currentCoroutineContext().ensureActive()
                    if (latestWrite.get() == generation && temp.length() <= MAX_FILE_BYTES)
                        Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Optional cache, including unavailable directories and invalid frames.
                } catch (_: OutOfMemoryError) {
                    // The note is already saved. Pixels can be generated on the next open.
                } finally { runCatching { temp.delete() } }
            }
        }
    }

    suspend fun read(noteId: String, revision: String, position: ViewPosition, width: Int, height: Int,
        resolution: Float, strokes: List<StrokeTileCache.StrokeIdentity>): StrokeTileCache.ClosedTiles? =
        readFrame(noteId, revision, position, strokes, restrictTilesToViewport = false) { storedWidth, storedHeight, storedResolution ->
            storedWidth == width && storedHeight == height && storedResolution == resolution
        }

    suspend fun readPreview(noteId: String, revision: String, position: ViewPosition, verifiedBottom: Float,
        strokes: List<StrokeTileCache.StrokeIdentity>): StrokeTileCache.ClosedTiles? =
        readFrame(noteId, revision, position, strokes, restrictTilesToViewport = true) { width, height, resolution ->
            if (width !in 1..MAX_PREVIEW_DIMENSION || height !in 1..MAX_PREVIEW_DIMENSION || !verifiedBottom.isFinite()) {
                false
            } else {
                val scale = width / Viewport.WIDTH * position.zoom
                val requiredBottom = position.top + height / scale
                requiredBottom.isFinite() && requiredBottom <= verifiedBottom &&
                    resolution == StrokeTileCache.previewResolutionFor(position, width, height)
            }
        }

    private suspend fun readFrame(noteId: String, revision: String, position: ViewPosition,
        strokes: List<StrokeTileCache.StrokeIdentity>, restrictTilesToViewport: Boolean,
        acceptsDimensions: (Int, Int, Float) -> Boolean): StrokeTileCache.ClosedTiles? = withContext(Dispatchers.IO) {
        if (strokes.size !in 1..MAX_STROKES || file.length() !in PIXEL_BYTES.toLong()..MAX_FILE_BYTES) return@withContext null
        val bitmaps = mutableListOf<Bitmap>()
        var valid = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            DigestInputStream(file.inputStream().buffered(), digest).use { checked ->
                val input = DataInputStream(checked)
                if (input.readInt() != VERSION || input.readInt() != BuildConfig.VERSION_CODE || input.readUTF() != Build.FINGERPRINT ||
                    input.readIdentifier() != noteId || input.readIdentifier() != revision || input.readFloat() != position.zoom ||
                    input.readFloat() != position.left || input.readFloat() != position.top) return@withContext null
                val width = input.readInt()
                val height = input.readInt()
                val resolution = input.readFloat()
                if (!acceptsDimensions(width, height, resolution) || input.readInt() != strokes.size) return@withContext null
                val viewportTiles = if (restrictTilesToViewport) {
                    val scale = width / Viewport.WIDTH * position.zoom
                    val cell = StrokeTileCache.SIZE / resolution
                    val lastX = floor((position.left + width / scale) / cell).toInt()
                    val lastY = floor((position.top + height / scale) / cell).toInt()
                    if (lastX == Int.MAX_VALUE || lastY == Int.MAX_VALUE) return@withContext null
                    (floor(position.left / cell).toInt()..lastX) to (floor(position.top / cell).toInt()..lastY)
                } else null
                for (stroke in strokes) {
                    if (input.readLong() != stroke.id || input.readIdentifier() != stroke.storageId) return@withContext null
                }
                val count = input.readInt()
                if (count !in 1..MAX_TILES) return@withContext null
                val pixels = ByteBuffer.allocate(PIXEL_BYTES)
                val keys = mutableSetOf<Pair<Int, Int>>()
                val tiles = List(count) {
                    currentCoroutineContext().ensureActive()
                    val x = input.readInt(); val y = input.readInt()
                    val size = input.readInt()
                    if (!keys.add(x to y) || size !in 1..strokes.size) return@withContext null
                    if (viewportTiles != null && (x !in viewportTiles.first || y !in viewportTiles.second)) return@withContext null
                    var previous = -1
                    val ids = List(size) {
                        val at = input.readInt()
                        if (at <= previous || at !in strokes.indices) return@withContext null
                        previous = at
                        strokes[at]
                    }
                    input.readFully(pixels.array())
                    pixels.clear()
                    val bitmap = Bitmap.createBitmap(TILE_SIZE, TILE_SIZE, Bitmap.Config.ARGB_8888)
                    bitmaps.add(bitmap)
                    bitmap.copyPixelsFromBuffer(pixels)
                    StrokeTileCache.ClosedTile(x, y, bitmap, ids)
                }
                val actual = digest.digest()
                checked.on(false)
                val expected = ByteArray(actual.size).also(input::readFully)
                if (!actual.contentEquals(expected) || input.read() != -1) return@withContext null
                valid = true
                StrokeTileCache.ClosedTiles(noteId, revision, position, width, height, resolution, strokes, tiles)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        catch (_: OutOfMemoryError) { null }
        finally { if (!valid) bitmaps.forEach(Bitmap::recycle) }
    }

    private fun DataOutputStream.writeIdentifier(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size in 1..128)
        writeByte(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.readIdentifier(): String {
        val size = readUnsignedByte()
        require(size in 1..128)
        return ByteArray(size).also(::readFully).toString(Charsets.UTF_8)
    }

    private companion object {
        // Increment when the renderer, bitmap composition or cache format changes.
        const val VERSION = 3
        const val MAX_STROKES = StrokeTileCache.MAX_REOPEN_STROKES
        const val MAX_PREVIEW_DIMENSION = 32_768
        const val TILE_SIZE = StrokeTileCache.SIZE + 2 * StrokeTileCache.PAD
        const val PIXEL_BYTES = TILE_SIZE * TILE_SIZE * 4
        const val MAX_FILE_BYTES = 20L * 1024 * 1024
        const val MAX_TILES = 16 * 1024 * 1024 / PIXEL_BYTES
        val writes = Mutex()
        val latestWrite = AtomicLong()
    }
}
