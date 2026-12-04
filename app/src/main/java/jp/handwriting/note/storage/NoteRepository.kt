package jp.handwriting.note.storage

import androidx.ink.brush.Brush
import androidx.ink.brush.StockBrushes
import androidx.ink.storage.decode
import androidx.ink.storage.encode
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInputBatch
import jp.handwriting.note.editor.EditorStroke
import jp.handwriting.note.editor.OrderedEdits
import net.neomenia.misqnotes.drawing.InkBrushes
import net.neomenia.misqnotes.drawing.InkStrokeRenderer
import net.neomenia.misqnotes.drawing.PressureCurve
import net.neomenia.misqnotes.drawing.PressureBasis
import java.io.*
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import androidx.core.graphics.createBitmap
import jp.handwriting.note.editor.EmbeddedImages
import jp.handwriting.note.editor.ViewPosition
import jp.handwriting.note.editor.Viewport
import jp.handwriting.note.editor.PreviewStarMark
import jp.handwriting.note.editor.PreviewMarkKind
import jp.handwriting.note.editor.SingleStrokeStar
import jp.handwriting.note.editor.StrokeIndex
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class NoteSnapshot(val manifest: NoteManifest, val entries: List<OrderedEdits.Entry<EditorStroke>>,
    val loadedIds: Set<Long>? = null, val addedSince: Long = Long.MAX_VALUE)
data class LoadedNote(val manifest: NoteManifest, val entries: List<OrderedEdits.Entry<EditorStroke>>, val recovered: Boolean,
    val partial: Boolean = false, val contentBottom: Float = 0f, val immutableRevisionId: String? = null)

class NoteRepository internal constructor(private val files: NoteFiles,
    private val persistDraft: ((String, () -> Unit) -> Unit)? = null,
    private val persist: (() -> Unit) -> Unit = { it() }) {
    internal val usesImmutable get() = true
    @Synchronized internal fun prepareMergePrimary(id: String) {
        files.format3.takeIf { it.store.current(id) != null }?.export(id, File(files.directory, "$id.misq"))
    }
    @Synchronized internal fun exportNotebook(id: String, target: File, checkpoint: () -> Unit) {
        check(!target.exists())
        files.format3.store.export(checkNotNull(files.format3.store.current(id)), target, checkpoint)
    }
    private val thumbnailKeys = mutableMapOf<String, Pair<NotePaper, List<String>>>()
    // Retain Ink's outline cache between saves instead of rebuilding the entire preview per pen lift.
    private val thumbnailRenderLock = Any()
    private val thumbnailRenderer by lazy { InkStrokeRenderer.create() }
    private var recent: LoadedNote? = null
    private var spatialSource: SpatialNoteSource? = null
    private val opening = Mutex()
    private data class DecodedViewport(
        val entries: List<OrderedEdits.Entry<EditorStroke>>,
        val pointCount: Long,
    )
    // Oldest to newest, with one shared budget across notes.
    private val decodedViewports = LinkedHashMap<String, DecodedViewport>()
    fun list(): List<NoteSummary> = listWithDeleted().notes
    @Synchronized internal fun listWithDeleted() = files.format3.listing()
    private fun writeDraft(id: String, block: () -> Unit) {
        persistDraft?.invoke(id, block) ?: persist(block)
    }
    fun create(title: String, paper: NotePaper = NotePaper()): NoteManifest {
        val id = UUID.randomUUID().toString()
        lateinit var created: NoteManifest
        synchronized(this) {
            writeDraft(id) { created = files.create(title, paper = paper, id = id) }
        }
        immutablePreview(created.info.id)
        return created
    }
    @Synchronized internal fun copyConflict(store: NoteConflicts, conflict: NoteConflict, title: String): NoteManifest {
        lateinit var manifest: NoteManifest
        persist {
            manifest = store.copy(conflict, title)
            files.format3.let { manifest = it.imported(File(files.directory, "${manifest.info.id}.misq")) }
        }
        return manifest
    }
    @Synchronized internal fun saveMerge(resolvedBranches: List<File> = emptyList(), write: (File) -> NoteManifest): NoteManifest {
        lateinit var manifest: NoteManifest
        persist {
            if (resolvedBranches.isNotEmpty()) files.format3.requireCurrentExport(MisqFile(resolvedBranches.first(), readOnlyAlias = true).summary().id)
            manifest = write(files.directory)
            files.format3.let { library ->
                val branches = resolvedBranches.mapNotNull(library::branchParent)
                manifest = library.imported(File(files.directory, "${manifest.info.id}.misq"), branches + listOfNotNull(library.store.current(manifest.info.id)?.id))
            }
            recent = null
            thumbnailKeys.remove(manifest.info.id)
            files.invalidateThumbnail(manifest.info.id)
        }
        return manifest
    }
    @Synchronized internal fun autoMergeConflict(store: NoteConflicts, conflict: NoteConflict): NoteManifest? {
        prepareMergePrimary(conflict.noteId)
        if (!store.canAutoMerge(conflict)) return null
        var manifest: NoteManifest? = null
        persist {
            files.format3.requireCurrentExport(conflict.noteId)
            manifest = store.autoMerge(conflict) { note -> files.format3.let { library ->
                val branch = library.branchParent(conflict.file)
                library.imported(File(files.directory, "${note.info.id}.misq"), listOfNotNull(library.store.current(note.info.id)?.id, branch))
            } }
            manifest?.let {
                recent = null
                files.invalidateThumbnail(it.info.id)
            }
        }
        return manifest
    }
    @Synchronized fun rename(id: String, title: String) = persist {
        files.rename(id, title)
        if (recent?.manifest?.info?.id == id) recent = null
    }
    @Synchronized fun delete(id: String) = persist {
        files.deleteNotebook(id)
        thumbnailKeys.remove(id)
        if (recent?.manifest?.info?.id == id) recent = null
    }
    fun preview(id: String): File {
        if (persistDraft != null) {
            if (files.localThumbnailIsCurrent(id)) return files.thumbnail(id)
            return immutablePreview(id)
        }
        if (files.thumbnailIsCurrent(id)) return files.storedThumbnail(id) ?: files.thumbnail(id)
        return immutablePreview(id)
    }
    internal fun previewBitmap(id: String): Bitmap? {
        val store = files.format3.store
        val root = store.current(id)?.takeUnless { it.deleted } ?: return null
        if (persistDraft != null) synchronized(this) {
            if (files.localThumbnailIsCurrent(id)) {
                val cached = files.thumbnail(id)
                BitmapFactory.decodeFile(cached.path)?.let { return it }
                cached.delete()
            }
        }
        if (root.thumbnail == null || root.thumbnailKey != store.previewKey(root)) {
            return BitmapFactory.decodeFile(immutablePreview(id).path)
        }
        val decoded = try {
            store.thumbnail(root)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        // Keep the existing repair/error path when the committed PNG cannot be displayed.
        return decoded ?: BitmapFactory.decodeFile(preview(id).path)
    }
    private fun immutablePreview(id: String): File {
        val source = synchronized(this) { files.spatial(id) } ?: return files.thumbnail(id)
        // Provider reads and native outline generation never hold the editor's save lock.
        val entries = source.load(0f, ImmutableNoteStore.PREVIEW_LIMIT, emptySet()) { ref, bytes ->
            OrderedEdits.Entry(ref.id, decodeStroke(ref.storageId, bytes))
        }
        thumbnail(source.manifest.info, entries, source.revisionId)
        return files.thumbnail(id)
    }
    internal fun updatePreview(id: String) {
        if (persistDraft != null && files.localThumbnailIsCurrent(id)) return
        if (!files.format3.thumbnailCurrent(id)) immutablePreview(id)
    }
    @Synchronized fun save(snapshot: NoteSnapshot) {
        val entries = snapshot.entries.associateBy { it.value.storageId }
        writeDraft(snapshot.manifest.info.id) {
            files.format3.save(snapshot.manifest, snapshot.entries.associate { it.value.storageId to it.value.placement },
                snapshot.loadedIds, snapshot.addedSince) { encodeStroke(entries.getValue(it).value) }
            files.invalidateThumbnail(snapshot.manifest.info.id)
        }
        recent = null
    }

    internal suspend fun loadVisible(id: String, aspect: Float, position: ViewPosition? = null): LoadedNote =
        loadVisible(id, aspect, position, null, null)

    internal suspend fun loadVisible(
        id: String,
        aspect: Float,
        position: ViewPosition?,
        viewportSize: Pair<Float, Float>?,
        onVerified: (suspend (NoteInfo, ViewPosition, Float, List<ImmutableNoteStore.VerifiedStroke>) -> Unit)?,
    ): LoadedNote = opening.withLock {
        val previous = decodedViewports.remove(id)
        val source = synchronized(this) {
            spatialSource = null
            files.spatial(id)
        } ?: return@withLock load(id)
        val manifest = source.manifest
        val viewport = position ?: manifest.info.position
        val top = viewport.top
        val bottom = if (viewportSize == null) top + Viewport.WIDTH * aspect / viewport.zoom
            else top + viewportSize.second / (viewportSize.first / Viewport.WIDTH * viewport.zoom)
        val context = currentCoroutineContext()
        val checkpoint = { context.ensureActive() }
        val entries = if (previous == null && onVerified == null && !source.recovered) {
            val plan = source.plan(top, bottom, emptySet(), checkpoint)
            if (canOverlapDecode(plan)) decodeVerifiedPacks(plan)
            else decodeVisible(plan.read(checkpoint), openingViewport = true)
        } else {
            // Even a cache hit verifies the whole pack and each requested body.
            val records = source.records(top, bottom, emptySet(), checkpoint)
            if (previous != null) reuseDecodedViewport(records, previous)
            else decodeOpenViewport(records, onVerified?.takeUnless { source.recovered }?.let { preview ->
                suspend { preview(manifest.info, viewport, bottom, records) }
            })
        }
        context.ensureActive()
        retainDecodedViewport(id, entries)
        synchronized(this) { spatialSource = source }
        LoadedNote(manifest, entries, source.recovered, partial = entries.size < manifest.strokes.size,
            contentBottom = source.bottom, immutableRevisionId = source.revisionId)
    }

    private suspend fun decodeOpenViewport(
        records: List<ImmutableNoteStore.VerifiedStroke>,
        onVerified: (suspend () -> Unit)?,
    ): List<OrderedEdits.Entry<EditorStroke>> = coroutineScope {
        val preview = if (onVerified != null && records.any(::isDenseInk)) launch { onVerified() } else null
        try {
            decodeVisible(records, openingViewport = true)
        } finally {
            // A late cache read should not delay the editable frame.
            preview?.cancel()
        }
    }

    private fun canOverlapDecode(plan: ImmutableNoteStore.VisibleRead): Boolean =
        plan.packCount > 1 && plan.rows.count { it.body.size >= DENSE_INK_BYTES } >= VISIBLE_DECODE_WORKERS &&
            plan.rows.all { it.body.size <= MAX_PIPELINED_BODY_BYTES }

    private suspend fun decodeVerifiedPacks(
        plan: ImmutableNoteStore.VisibleRead,
    ): List<OrderedEdits.Entry<EditorStroke>> = coroutineScope {
        val jobs = Channel<IndexedValue<ImmutableNoteStore.VerifiedStroke>>(Channel.RENDEZVOUS)
        val entries = arrayOfNulls<OrderedEdits.Entry<EditorStroke>>(plan.rows.size)
        val decoders = List(minOf(openingDecodeWorkers, entries.size)) {
            async(visibleDecodeDispatcher) {
                for ((index, record) in jobs) {
                    ensureActive()
                    entries[index] = decodeVerifiedStroke(record)
                }
            }
        }
        try {
            val context = currentCoroutineContext()
            plan.forEachVerifiedPack({ context.ensureActive() }) { pack ->
                // Each handoff waits for a free worker. The reader holds one
                // verified pack while other packs' strokes are decoded.
                for (record in pack) jobs.send(record)
            }
        } finally {
            jobs.close()
        }
        decoders.awaitAll()
        entries.map { checkNotNull(it) }
    }

    private suspend fun reuseDecodedViewport(
        records: List<ImmutableNoteStore.VerifiedStroke>,
        previous: DecodedViewport,
    ): List<OrderedEdits.Entry<EditorStroke>> {
        // Both lists are ordered by stroke ID. A changed viewport can overlap part of the last one.
        var before = 0
        val matching = records.map { (ref, _, bodyHash) ->
            while (before < previous.entries.size && previous.entries[before].id < ref.id) before++
            previous.entries.getOrNull(before)?.takeIf {
                it.id == ref.id && it.value.storageId == ref.storageId && it.value.verifiedBodyHash == bodyHash
            }
        }
        val missing = records.filterIndexed { index, _ -> matching[index] == null }
        val decoded = decodeVisible(missing, openingViewport = true).iterator()
        return matching.map { it ?: decoded.next() }
    }

    private fun retainDecodedViewport(id: String, entries: List<OrderedEdits.Entry<EditorStroke>>) {
        if (entries.size !in 1..MAX_CACHED_STROKES) return
        var points = 0L
        for (entry in entries) {
            val ink = entry.value.inkOrNull ?: return
            points += ink.inputs.size
            if (points > MAX_CACHED_POINTS) return
        }
        decodedViewports[id] = DecodedViewport(entries, points)
        var cachedPoints = decodedViewports.values.sumOf { it.pointCount }
        var cachedStrokes = decodedViewports.values.sumOf { it.entries.size }
        val oldest = decodedViewports.values.iterator()
        while (decodedViewports.size > MAX_CACHED_VIEWPORTS ||
            cachedPoints > MAX_CACHED_POINTS || cachedStrokes > MAX_CACHED_STROKES) {
            val evicted = oldest.next()
            cachedPoints -= evicted.pointCount
            cachedStrokes -= evicted.entries.size
            oldest.remove()
        }
    }

    internal suspend fun retainsDecodedStrokes(noteId: String, strokes: Set<Stroke>): Boolean = opening.withLock {
        val viewport = decodedViewports[noteId] ?: return@withLock false
        val retained = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Stroke, Boolean>())
        viewport.entries.forEach { entry -> entry.value.inkOrNull?.let(retained::add) }
        retained.containsAll(strokes)
    }

    internal suspend fun loadRegion(id: String, top: Float, bottom: Float, loaded: Set<Long>): List<OrderedEdits.Entry<EditorStroke>> {
        val source = synchronized(this) { checkNotNull(spatialSource?.takeIf { it.manifest.info.id == id }) }
        val context = currentCoroutineContext()
        return decodeVisible(source.records(top, bottom, loaded) { context.ensureActive() })
    }
    internal fun regionPending(id: String, top: Float, bottom: Float, loaded: Set<Long>): Boolean {
        val source = synchronized(this) { spatialSource?.takeIf { it.manifest.info.id == id } }
        return source?.pending(top, bottom, loaded) == true
    }

    private suspend fun decodeVisible(
        records: List<ImmutableNoteStore.VerifiedStroke>,
        checkpoint: () -> Unit = {},
        openingViewport: Boolean = false,
    ): List<OrderedEdits.Entry<EditorStroke>> = coroutineScope {
        if (records.isEmpty()) return@coroutineScope emptyList()
        suspend fun decode(record: ImmutableNoteStore.VerifiedStroke): OrderedEdits.Entry<EditorStroke> {
            currentCoroutineContext().ensureActive()
            checkpoint()
            return decodeVerifiedStroke(record)
        }
        val dense = records.any(::isDenseInk)
        // Keep the wider worker pool for expensive foreground opens. Prefetch
        // keeps its smaller batches so it competes less with pen input.
        val workers = if (openingViewport && dense) openingDecodeWorkers else VISIBLE_DECODE_WORKERS
        val balancedBatchSize = (records.size - 1) / workers + 1
        val batches = records.chunked(if (dense) balancedBatchSize else maxOf(32, balancedBatchSize))
        val batchWeights = if (dense) batches.map { batch -> batch.sumOf { it.bytes.size.toLong() } } else emptyList()
        // Fixed batches avoid per-stroke scheduling when their estimated costs are comparable.
        val redistribute = batchWeights.isNotEmpty() && batchWeights.max() * batchWeights.size * 2 > batchWeights.sum() * 3
        val entries = if (redistribute) {
            // Long strokes often have consecutive IDs. Start larger bodies first and let each
            // worker take another record as it finishes, then return entries in their saved order.
            val work = records.indices.sortedByDescending { records[it].bytes.size }
            val next = AtomicInteger()
            val decoded = arrayOfNulls<OrderedEdits.Entry<EditorStroke>>(records.size)
            List(minOf(workers, records.size)) {
                async(visibleDecodeDispatcher) {
                    while (true) {
                        val task = next.getAndIncrement()
                        if (task >= work.size) break
                        val index = work[task]
                        decoded[index] = decode(records[index])
                    }
                }
            }.awaitAll()
            decoded.map { checkNotNull(it) }
        } else {
            batches.map { batch ->
                async(visibleDecodeDispatcher) { batch.map { decode(it) } }
            }.awaitAll().flatten()
        }
        checkpoint()
        entries
    }

    private fun decodeVerifiedStroke(record: ImmutableNoteStore.VerifiedStroke): OrderedEdits.Entry<EditorStroke> {
        val (ref, bytes, bodyHash) = record
        val stroke = decodeStroke(ref.storageId, bytes).withVerifiedBodyHash(bodyHash)
        // Prepare the spatial index bounds off the main thread.
        stroke.bounds
        return OrderedEdits.Entry(ref.id, stroke)
    }
    internal suspend fun loadNextRegion(id: String, top: Float, bottom: Float, loaded: Set<Long>,
        checkpoint: () -> Unit): List<OrderedEdits.Entry<EditorStroke>> {
        val source = synchronized(this) { checkNotNull(spatialSource?.takeIf { it.manifest.info.id == id }) }
        val records = source.nextRecords(top, bottom, loaded, checkpoint)
        // Native outline generation must not hold the repository lock while the user saves/navigates.
        return decodeVisible(records, checkpoint)
    }

    internal suspend fun loadForExport(id: String): LoadedNote {
        val source = synchronized(this) { checkNotNull(files.spatial(id)) }
        val context = currentCoroutineContext()
        val records = source.allRecords { context.ensureActive() }
        val entries = decodeVisible(records)
        return LoadedNote(source.manifest, entries, source.recovered, immutableRevisionId = source.revisionId)
    }

    internal suspend fun loadPreviewStarIndex(id: String, expectedRevision: String): Pair<String, List<PreviewStarMark>>? {
        val source = synchronized(this) {
            spatialSource?.takeIf { it.manifest.info.id == id && it.revisionId == expectedRevision }
                ?: files.spatial(id)?.takeIf { it.revisionId == expectedRevision }
        } ?: return null
        val context = currentCoroutineContext()
        val marks = mutableListOf<PreviewStarMark>()
        source.planAll { context.ensureActive() }.forEachVerifiedPack({ context.ensureActive() }) { pack ->
            for (indexed in pack) {
                context.ensureActive()
                val record = indexed.value
                val kind = previewMarkKind(record.bytes) ?: continue
                marks += PreviewStarMark(record.ref.id, record.ref.storageId,
                    StrokeIndex.Bounds(0f, record.placement.top, Viewport.WIDTH, record.placement.bottom), kind)
            }
        }
        return source.revisionId to marks
    }

    @Synchronized fun load(id: String): LoadedNote {
        val current = files.read(id)
        recent?.takeIf { it.manifest == current.manifest }?.let { return it.copy(recovered = it.recovered || current.recovered) }
        // Corruption of the latest revision must not become an editable older snapshot.
        return load(current.manifest, current.recovered).also { recent = it }
    }
    private fun load(manifest: NoteManifest, recovered: Boolean) = LoadedNote(
        manifest, files.readStrokes(manifest.info.id, manifest.strokes.sortedBy { it.id }) { ref, bytes ->
            OrderedEdits.Entry(ref.id, decodeStroke(ref.storageId, bytes))
        }, recovered,
    )
    private fun thumbnail(info: NoteInfo, strokes: List<OrderedEdits.Entry<EditorStroke>>, expectedRevision: String) {
        val limit = ImmutableNoteStore.PREVIEW_LIMIT
        val entries = strokes.filter { entry -> entry.value.bounds?.let { it.xMax >= 0 && it.yMax >= 0 && it.xMin <= limit && it.yMin <= limit } == true }
        val previewPaper = NotePaper(color = info.paper.color)
        val key = previewPaper to entries.map { it.value.storageId }
        val target = files.thumbnail(info.id)
        synchronized(this) {
            if (files.format3.store.current(info.id)?.id != expectedRevision) return
            if (target.exists()) {
                val current = if (persistDraft != null) files.localThumbnailIsCurrent(info.id) else files.thumbnailIsCurrent(info.id)
                val previousKey = thumbnailKeys[info.id]
                if (previousKey == key || (previousKey == null && current)) {
                    if (current) thumbnailKeys[info.id] = key
                    else runCatching { publishThumbnail(info.id, expectedRevision, key) }
                    return
                }
            }
        }
        // A preview is a disposable cache; it must never prevent the note from being saved.
        runCatching {
            val directory = checkNotNull(target.parentFile)
            if (!directory.isDirectory) directory.mkdirs()
            val temporary = File.createTempFile(".thumbnail-", ".tmp", directory)
            try {
                if (entries.isEmpty()) renderThumbnail(temporary, previewPaper.color, entries)
                else synchronized(thumbnailRenderLock) { renderThumbnail(temporary, previewPaper.color, entries) }
                publishThumbnail(info.id, expectedRevision, key, temporary)
            } finally { temporary.delete() }
        }
    }
    private fun publishThumbnail(id: String, expectedRevision: String, key: Pair<NotePaper, List<String>>, image: File? = null) {
        synchronized(this) {
            if (files.format3.store.current(id)?.id != expectedRevision) return
            if (persistDraft != null) {
                if (files.saveLocalThumbnail(id, expectedRevision, image)) thumbnailKeys[id] = key
                return
            }
            // Remote incoming revisions can change the head without taking the repository lock.
            persist {
                if (files.format3.store.current(id)?.id == expectedRevision) {
                    if (image != null) Files.move(image.toPath(), files.thumbnail(id).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                    files.markThumbnailCurrent(id, expectedRevision)
                    thumbnailKeys[id] = key
                }
            }
        }
    }
    private fun renderThumbnail(target: File, color: Int, entries: List<OrderedEdits.Entry<EditorStroke>>) {
        val bitmap = createBitmap(320, 320)
        try {
            val canvas = Canvas(bitmap); val transform = Matrix().apply { setScale(0.32f, 0.32f) }
            canvas.concat(transform)
            canvas.drawColor(color)
            entries.sortedBy { it.id }.forEach {
                if (it.value.image != null) EmbeddedImages.draw(canvas, checkNotNull(it.value.image))
                else thumbnailRenderer.draw(canvas, it.value.ink, transform)
            }
            FileOutputStream(target).use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.fd.sync()
            }
        } finally {
            bitmap.recycle()
        }
    }
    companion object {
        private const val VISIBLE_DECODE_WORKERS = 4
        private const val DENSE_INK_BYTES = 2048
        private const val MAX_PIPELINED_BODY_BYTES = 4 * 1024 * 1024
        private const val MAX_CACHED_VIEWPORTS = 4
        private const val MAX_CACHED_STROKES = 4096
        private const val MAX_CACHED_POINTS = 256_000L
        private const val INK_HEADER = 0x484E5331
        private val openingDecodeWorkers = if (Runtime.getRuntime().availableProcessors() >= 8) 6 else VISIBLE_DECODE_WORKERS
        @OptIn(ExperimentalCoroutinesApi::class)
        private val visibleDecodeDispatcher = Dispatchers.Default.limitedParallelism(openingDecodeWorkers)
        private fun isDenseInk(record: ImmutableNoteStore.VerifiedStroke): Boolean =
            record.bytes.size >= DENSE_INK_BYTES && java.nio.ByteBuffer.wrap(record.bytes).int == INK_HEADER

        fun encodeStroke(stroke: EditorStroke): ByteArray {
            stroke.image?.let { return it.encode() }
            val ink = stroke.ink
            val curve = InkBrushes.curveFor(ink.brush.family)
            val kind = if (curve?.spline?.tangents != null) 8 else if (curve?.spline?.basis == PressureBasis.BEZIER_CONTROLS) 7 else if (curve?.spline != null) 6 else if (curve?.bezier != null) 5 else if (curve != null) 4 else when (ink.brush.family) {
                StockBrushes.pressurePen(StockBrushes.PressurePenVersion.V1) -> 1
                StockBrushes.marker(StockBrushes.MarkerVersion.V1) -> 2
                InkBrushes.highlighter -> 3
                else -> error("Unsupported brush family")
            }
            val inputs = ByteArrayOutputStream().also { ink.inputs.encode(it) }.toByteArray()
            return ByteArrayOutputStream().also { buffer -> DataOutputStream(buffer).use { out ->
                out.writeInt(INK_HEADER); out.writeInt(if (stroke.underlineMark) 7 else when (kind) { 8 -> 6; 7 -> 5; 6 -> 4; 5 -> 3; 4 -> 2; else -> 1 }); out.writeInt(kind)
                curve?.let {
                    if (kind >= 5) PressureCurveCodec.write(out, it)
                    else { out.writeInt(it.minimumPercent); out.writeInt(it.exponentPercent) }
                }
                out.writeInt(ink.brush.colorIntArgb); out.writeFloat(ink.brush.size); out.writeFloat(ink.brush.epsilon)
                out.writeInt(inputs.size); out.write(inputs)
                if (stroke.underlineMark) out.writeInt(UNDERLINE_MARK_TRAILER)
            } }.toByteArray()
        }
        fun decodeStroke(storageId: String, bytes: ByteArray): EditorStroke {
            if (bytes.size >= 4 && java.nio.ByteBuffer.wrap(bytes).int == ImageRecord.MAGIC)
                return EditorStroke(ImageRecord.decode(bytes), storageId)
            return parseInk(bytes) { kind, curve, color, size, epsilon, inputs, underlineMark ->
                val family = when (kind) {
                    1 -> StockBrushes.pressurePen(StockBrushes.PressurePenVersion.V1)
                    2 -> StockBrushes.marker(StockBrushes.MarkerVersion.V1)
                    3 -> InkBrushes.highlighter
                    else -> InkBrushes.pressurePen(checkNotNull(curve))
                }
                EditorStroke(Stroke(Brush.createWithColorIntArgb(family, color, size, epsilon), inputs), storageId, underlineMark)
            }
        }

        private inline fun <T> parseInk(bytes: ByteArray,
            consume: (Int, PressureCurve?, Int, Float, Float, StrokeInputBatch, Boolean) -> T): T {
            val input = DataInputStream(ByteArrayInputStream(bytes))
            require(input.readInt() == INK_HEADER) { "Unsupported stroke header" }
            val version = input.readInt(); val kind = input.readInt()
            require(version == 1 && kind in 1..3 || version == 2 && kind == 4 || version == 3 && kind == 5 || version == 4 && kind == 6 || version == 5 && kind == 7 || version == 6 && kind == 8 || version == 7 && kind in 1..8) { "Unsupported stroke version" }
            val curve = when (kind) {
                4 -> PressureCurve(input.readInt(), input.readInt())
                5 -> PressureCurveCodec.read(input).also { require(it.bezier != null) }
                6 -> PressureCurveCodec.read(input).also {
                    val spline = it.spline
                    require(spline?.basis == PressureBasis.INTERPOLATED && spline.tangents == null)
                }
                7 -> PressureCurveCodec.read(input).also { require(it.spline?.basis == PressureBasis.BEZIER_CONTROLS) }
                8 -> PressureCurveCodec.read(input).also { require(it.spline?.tangents != null) }
                else -> null
            }
            val color = input.readInt(); val size = input.readFloat(); val epsilon = input.readFloat()
            require(size.isFinite() && size in 0.1f..100f && epsilon.isFinite() && epsilon > 0 && epsilon <= size)
            val count = input.readInt(); require(count > 0 && (if (version == 7) count + 4 == input.available() else count == input.available()))
            val inputs = if (version == 7) {
                val encodedInputs = ByteArray(count); input.readFully(encodedInputs)
                StrokeInputBatch.decode(ByteArrayInputStream(encodedInputs))
            } else StrokeInputBatch.decode(input)
            val underlineMark = if (version == 7) {
                require(input.readInt() == UNDERLINE_MARK_TRAILER) { "Invalid underline marker" }
                true
            } else false
            return consume(kind, curve, color, size, epsilon, inputs, underlineMark)
        }

        private fun previewMarkKind(bytes: ByteArray): PreviewMarkKind? {
            if (bytes.size < 4) return null
            val header = java.nio.ByteBuffer.wrap(bytes).int
            if (header == ImageRecord.MAGIC) return null
            return parseInk(bytes) { _, _, _, _, _, inputs, underlineMark ->
                when {
                    SingleStrokeStar.matches(inputs) -> PreviewMarkKind.STAR
                    underlineMark -> PreviewMarkKind.UNDERLINE
                    else -> null
                }
            }
        }
        private const val UNDERLINE_MARK_TRAILER = 0x554E4431
    }
}
