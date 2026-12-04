package jp.handwriting.note.editor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.util.LruCache
import jp.handwriting.note.storage.ContentHash
import jp.handwriting.note.storage.NotePaper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Small raster bands for the side preview, derived from the notebook and safe to discard. */
internal class NotePreviewRasters(private val directory: File? = null) {
    private data class Band(val revision: Long, val paper: NotePaper, val top: Float, val bottom: Float)

    private val memory = object : LruCache<Band, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: Band, value: Bitmap) = value.allocationByteCount
    }

    suspend fun render(
        revision: Long,
        diskRevision: String?,
        paper: NotePaper,
        bounds: RectF,
        strokes: suspend () -> List<EditorStroke>,
    ): Bitmap {
        val key = Band(revision, paper, bounds.top, bounds.bottom)
        memory.get(key)?.let { return it }
        val file = if (directory == null || diskRevision == null) null else {
            val digest = ContentHash.digest("$diskRevision/$paper/${bounds.top}/${bounds.bottom}".encodeToByteArray())
            File(directory, "$digest.webp")
        }
        val cached = if (file == null) null else withContext(cacheIo) { read(file) }
        val bitmap = cached ?: withContext(rasterWorkers) {
            val contents = strokes()
            val context = currentCoroutineContext()
            val stars = contents.mapNotNullTo(mutableSetOf()) { stroke ->
                context.ensureActive()
                stroke.storageId.takeIf { stroke.inkOrNull?.let { SingleStrokeStar.matches(it.inputs) } == true }
            }
            NoteExport.preview(contents, paper, bounds, stars, maxWidth = WIDTH, maxHeight = MAX_HEIGHT)
        }
        memory.put(key, bitmap)
        if (cached == null && file != null) withContext(cacheIo) { write(file, bitmap) }
        return bitmap
    }

    private fun read(file: File): Bitmap? = runCatching {
        if (!file.isFile || file.length() > MAX_FILE_BYTES) return null
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, size)
        if (size.outWidth !in 1..WIDTH || size.outHeight !in 1..MAX_HEIGHT) return null
        BitmapFactory.decodeFile(file.path)?.also { file.setLastModified(System.currentTimeMillis()) }
    }.getOrNull()

    @Suppress("DEPRECATION") // WEBP_LOSSY was added in API 30. WEBP with a quality under 100 is lossy.
    private fun write(file: File, bitmap: Bitmap) {
        runCatching {
            val parent = checkNotNull(file.parentFile)
            parent.mkdirs()
            val temp = File.createTempFile("band-", ".tmp", parent)
            try {
                val encoded = temp.outputStream().buffered().use { bitmap.compress(Bitmap.CompressFormat.WEBP, 76, it) }
                if (!encoded || temp.length() > MAX_FILE_BYTES) return
                Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                val files = parent.listFiles { child -> child.extension == "webp" }.orEmpty()
                var remaining = files.sumOf { it.length() }
                for (old in files.sortedBy { it.lastModified() }) {
                    if (remaining <= DISK_LIMIT) break
                    val size = old.length()
                    if (old.delete()) remaining -= size
                }
            } finally {
                temp.delete()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private companion object {
        const val WIDTH = 192
        const val MAX_HEIGHT = 768
        const val MAX_FILE_BYTES = 512L * 1024
        const val DISK_LIMIT = 12L * 1024 * 1024
        val cacheIo = Dispatchers.IO.limitedParallelism(1)
        val rasterWorkers = Dispatchers.Default.limitedParallelism(2)
    }
}
