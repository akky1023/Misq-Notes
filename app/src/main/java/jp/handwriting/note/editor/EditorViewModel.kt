package jp.handwriting.note.editor

import net.neomenia.misqnotes.drawing.CircularEraser
import net.neomenia.misqnotes.drawing.InkBrushes
import net.neomenia.misqnotes.drawing.LocalStrokeGeometry
import net.neomenia.misqnotes.drawing.PressureCurve
import net.neomenia.misqnotes.drawing.StrokeFidelity
import net.neomenia.misqnotes.drawing.WorldPoint
import jp.handwriting.note.AppMessages
import jp.handwriting.note.R

import androidx.ink.brush.Brush
import androidx.ink.brush.StockBrushes
import androidx.ink.geometry.Box
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import jp.handwriting.note.storage.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.max
import kotlin.math.min

enum class EditorTool { PEN, HIGHLIGHTER, ERASER, LASSO }
data class EditorUi(
    val tool: EditorTool = EditorTool.PEN,
    val temporaryEraser: Boolean = false,
    val temporaryLasso: Boolean = false,
    val color: Int = 0xFF202B33.toInt(),
    val size: Float = PenStyle.displayWidth(3f),
    val selectionCount: Int = 0,
    val strokes: Int = 0,
    val busy: Boolean = false,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val contentRevision: Long = 0,
    val loadingRegion: Boolean = false,
    val loadingRest: Boolean = false,
    val partialContent: Boolean = false,
)
class EditorStroke private constructor(val inkOrNull: Stroke?, val image: ImageRecord?, val storageId: String,
    internal val verifiedBodyHash: String? = null, val underlineMark: Boolean = false) {
    constructor(ink: Stroke, storageId: String = UUID.randomUUID().toString(), underlineMark: Boolean = false) : this(ink, null, storageId, null, underlineMark)
    constructor(image: ImageRecord, storageId: String = UUID.randomUUID().toString()) : this(null, image, storageId)
    val ink: Stroke get() = checkNotNull(inkOrNull)
    internal fun withVerifiedBodyHash(hash: String) = EditorStroke(inkOrNull, image, storageId, hash, underlineMark)
    internal fun withUnderlineMark() = EditorStroke(ink, underlineMark = true)
    val bounds: Box? by lazy { image?.let { androidx.ink.geometry.ImmutableBox.fromTwoPoints(
        androidx.ink.geometry.ImmutableVec(it.left, it.top), androidx.ink.geometry.ImmutableVec(it.left + it.width, it.top + it.height))
    } ?: inkOrNull?.shape?.computeBoundingBox() }
    internal val placement: StrokePlacement get() = bounds.let { box ->
        StrokePlacement(image?.top ?: ink.inputs[0].y, box?.yMin ?: 0f, box?.yMax ?: 0f)
    }
    internal fun translated(dx: Float, dy: Float): EditorStroke {
        image?.let { return EditorStroke(it.translated(dx, dy)) }
        val moved = MutableStrokeInputBatch()
        for (i in 0 until ink.inputs.size) {
            val p = ink.inputs[i]
            require((p.x + dx).isFinite() && (p.y + dy).isFinite())
            moved.add(p.toolType, p.x + dx, p.y + dy, p.elapsedTimeMillis,
                p.strokeUnitLengthCm, p.pressure, p.tiltRadians, p.orientationRadians)
        }
        return EditorStroke(Stroke(ink.brush, moved), underlineMark = underlineMark)
    }
}
data class WorkspaceUi(
    val current: NoteInfo? = null, val notes: List<NoteSummary> = emptyList(),
    val workingMessage: Int = R.string.operation_processing,
    val working: Boolean = false, val saving: Boolean = false, val error: String? = null,
    val recovered: Boolean = false,
    val saveFailed: Boolean = false,
    val syncing: Boolean = false, val syncError: String? = null,
    val initializing: Boolean = false,
)

internal data class PaletteUi(val colors: List<Int> = SavedColors.defaults, val saving: Boolean = false, val error: String? = null)
internal data class ToolPreferencesUi(val value: ToolPreferences = ToolPreferences(), val saving: Boolean = false, val error: String? = null)
internal data class LibraryUi(val value: LibraryPreferences = LibraryPreferences(), val saving: Boolean = false, val error: String? = null)
internal data class SelectionOverlay(val left: Float, val top: Float, val right: Float, val bottom: Float, val enabled: Boolean, val canCapture: Boolean = true)
internal data class StorageLocationUi(val label: String = AppMessages.text(R.string.storage_default), val custom: Boolean = false, val format3: Boolean = false,
    val settingsVersions: List<SettingsVersion> = emptyList())
internal data class ConflictsUi(val items: List<NoteConflict> = emptyList(), val error: String? = null, val opening: Boolean = false)
internal data class MergeReviewUi(val conflict: NoteConflict? = null, val session: MergeReviewSession? = null,
    val loading: Boolean = false, val saving: Boolean = false, val error: String? = null,
    val candidates: List<NoteConflict> = emptyList())

class EditorViewModel : ViewModel() {
    val edits = OrderedEdits<EditorStroke>()
    val penButton = PenButtonState()
    private val mutableUi = MutableStateFlow(EditorUi())
    val ui = mutableUi.asStateFlow()
    private val mutableWorkspace = MutableStateFlow(WorkspaceUi(working = true, initializing = true))
    val workspace = mutableWorkspace.asStateFlow()
    private val mutableOpeningNotePreview = MutableStateFlow<OpeningNotePreview?>(null)
    internal val openingNotePreview = mutableOpeningNotePreview.asStateFlow()
    internal var openingDiskTiles: StrokeTileCache.ClosedTiles? = null
    private val mutablePalette = MutableStateFlow(PaletteUi())
    internal val palette = mutablePalette.asStateFlow()
    private var paletteSaves: SaveQueue<SavedPalettes>? = null
    private var savedPalettes = SavedPalettes()
    private var paletteTool = EditorTool.PEN
    private val mutablePreferences = MutableStateFlow(ToolPreferencesUi())
    internal val preferences = mutablePreferences.asStateFlow()
    private val mutableSelectionOverlay = MutableStateFlow<SelectionOverlay?>(null)
    internal val selectionOverlay = mutableSelectionOverlay.asStateFlow()
    private val mutableClipboardAvailable = MutableStateFlow(false)
    internal val clipboardAvailable = mutableClipboardAvailable.asStateFlow()
    private var strokeClipboard: StrokeClipboard? = null
    private val mutableZoomPercent = MutableStateFlow(100)
    internal val zoomPercent = mutableZoomPercent.asStateFlow()
    private val mutableZoomInteraction = MutableStateFlow(0L)
    internal val zoomInteraction = mutableZoomInteraction.asStateFlow()
    private val mutablePenNavigationActive = MutableStateFlow(false)
    internal val penNavigationActive = mutablePenNavigationActive.asStateFlow()
    internal fun penNavigationActive(active: Boolean) { mutablePenNavigationActive.value = active }
    private var preferenceSaves: SaveQueue<ToolPreferences>? = null
    private val mutableLibrary = MutableStateFlow(LibraryUi())
    internal val library = mutableLibrary.asStateFlow()
    private var librarySaves: SaveQueue<LibraryPreferences>? = null
    internal val contentBottom get() = maxOf(index.bottom, if (lazyBase != null) lazyBottom else 0f)
    private var penColor = mutableUi.value.color
    private var penSize = mutableUi.value.size
    private var selectionWorking = false
    private var selectionGesture = false
    internal var insertingSpace = false
        private set
    private var spaceInsertionY: Float? = null
    private var spacePrepareJob: Job? = null
    private var spacePrefetchJob: Deferred<List<OrderedEdits.Entry<EditorStroke>>>? = null
    private val selection = linkedMapOf<Long, EditorStroke>()
    private var selectedStorageIds = emptySet<String>()
    internal var selectionOffset = WorldPoint(0f, 0f)
        private set
    internal var selectionBounds: StrokeIndex.Bounds? = null
        private set
    internal var selectionScale = 1f
        private set
    internal val resizableImage get() = selection.values.singleOrNull()?.image
    val viewport = Viewport()
    private val mutableVisibleRegion = MutableStateFlow(StrokeIndex.Bounds(0f, 0f, Viewport.WIDTH, 1000f))
    internal val visibleRegion = mutableVisibleRegion.asStateFlow()
    private val index = StrokeIndex<EditorStroke>()
    internal var canvasRevision = 0L
        private set
    private var repository: NoteRepository? = null
    private var previewStarIndexDisk: PreviewStarIndexDisk? = null
    private var previewStarIndexMemory: Pair<Pair<String, String>, List<PreviewStarMark>>? = null
    private val previewStarIndexMutex = Mutex()
    private data class PendingSave(val info: NoteInfo, val nextId: Long, val entries: PersistentEntries<EditorStroke>,
        val changes: Map<Long, Long>)
    private val strokeChanges = mutableMapOf<Long, Long>()
    private var strokeChangeVersion = 0L
    private var applyingRead = false
    private var lazyBase: NoteManifest? = null
    private var lazyBottom = 0f
    private val hydrated = mutableSetOf<Long>()
    private var regionJob: kotlinx.coroutines.Job? = null
    private var regionRun = 0L
    private var backgroundLoadJob: kotlinx.coroutines.Job? = null
    private var backgroundRun = 0L
    private var backgroundLoading = false
    private var regionLoading = false
    internal var viewportGestureActive = false
    internal val prefetchIdle = PrefetchIdleGate()
    private var regionFailed = false
    private var regionTop = Float.NaN
    private var regionBottom = Float.NaN
    private var hydratingAll = false
    private var initialViewportSize = 1f to 2f
    private var saves: SaveQueue<PendingSave>? = null
    private var previewSaves: SaveQueue<String>? = null
    private var viewPositions: NoteViewPositions? = null
    private var positionSaves: SaveQueue<Pair<String, ViewPosition>>? = null
    private var lastPosition: Pair<String, ViewPosition>? = null
    private var restoring = false
    private var lastRevision = -1L
    private var starting = false
    private var storageDirectory: File? = null
    private var notebookStorage: NotebookStorage? = null
    private val mutableStorageLocation = MutableStateFlow(StorageLocationUi())
    internal val storageLocation = mutableStorageLocation.asStateFlow()
    private val mutableConflicts = MutableStateFlow(ConflictsUi())
    internal val conflicts = mutableConflicts.asStateFlow()
    private var conflictStore: NoteConflicts? = null
    private var conflictScan: kotlinx.coroutines.Job? = null
    private val mutableMergeReview = MutableStateFlow(MergeReviewUi())
    internal val mergeReview = mutableMergeReview.asStateFlow()
    private var mergeJob: kotlinx.coroutines.Job? = null
    private var mergeToken = 0L
    private var mergeCache: File? = null
    internal fun configureStorage(context: android.content.Context, directory: File = context.filesDir, cache: File = context.cacheDir) {
        initialViewportSize = context.resources.displayMetrics.let {
            it.widthPixels.coerceAtLeast(1).toFloat() to it.heightPixels.coerceAtLeast(1).toFloat()
        }
        mergeCache = File(cache, "merge-reviews")
        previewStarIndexDisk = PreviewStarIndexDisk(File(cache, "preview-star-index"))
        closedTileDisk = ClosedStrokeTileDisk(cache)
        previewRasters = NotePreviewRasters(File(cache, "note-preview-v1"))
        if (notebookStorage == null) {
            notebookStorage = NotebookStorage(context.applicationContext, directory, viewModelScope)
            notebookStorage!!.onRemoteUpdate = { withContext(Dispatchers.Main) { refreshRemoteLibrary(directory) } }
            viewModelScope.launch { notebookStorage!!.syncState.collect { state ->
                val custom = notebookStorage!!.uri != null
                mutableWorkspace.value = mutableWorkspace.value.copy(syncing = custom && state.saving,
                    syncError = state.error?.takeIf { custom }?.let { AppMessages.text(R.string.save_failed, it) })
                refreshStorageLocation()
            } }
        }
        refreshStorageLocation()
    }
    private fun refreshStorageLocation() {
        notebookStorage?.let { mutableStorageLocation.value = StorageLocationUi(it.label, it.uri != null, it.usesImmutable, it.settingsVersions) }
        if (notebookStorage?.uri == null) mutableWorkspace.value = mutableWorkspace.value.copy(syncing = false, syncError = null)
    }
    private var closing = false
    // Viewport changes are saved locally and never make a note dirty.
    private data class SaveStamp(val note: String, val revision: Long, val color: Int, val size: Float, val paper: NotePaper)
    private var lastStamp: SaveStamp? = null
    private var lastGeneration: Long? = null
    var onCanvasChange: (() -> Unit)? = null
    internal var detachedStrokeTiles: StrokeTileCache.CompletedTiles? = null
    internal var captureClosedStrokeTiles: ((String) -> StrokeTileCache.ClosedTiles?)? = null
    private var openEditsRevision = -1L
    internal var openingPreviewRevision: String? = null
        private set
    private var previewRasters = NotePreviewRasters()

    internal fun previewRasterSnapshot(): suspend (android.graphics.RectF) -> android.graphics.Bitmap =
        checkNotNull(previewRasterSnapshotOrNull())

    internal fun previewRasterSnapshotOrNull(noteId: String? = null): (suspend (android.graphics.RectF) -> android.graphics.Bitmap)? {
        val note = mutableWorkspace.value.current ?: return null
        if (noteId != null && note.id != noteId) return null
        val entries = edits.snapshot()
        val revision = edits.revision
        val diskRevision = openingPreviewRevision.takeIf { revision == openEditsRevision }
        val unloadedNote = lazyBase?.info?.id
        val loaded = if (unloadedNote != null) hydrated.toSet() else emptySet()
        val repo = repository
        return { band ->
            previewRasters.render(revision, diskRevision, note.paper, band) {
                // Keep candidates near the boundary for the enlarged star outline.
                val top = band.top - 64f
                val bottom = band.bottom + 64f
                val missing = if (unloadedNote == null || repo == null) emptyList() else withContext(Dispatchers.IO) {
                    repo.loadRegion(unloadedNote, top, bottom, loaded)
                }
                val context = currentCoroutineContext()
                val contents = entries.filter { entry ->
                    context.ensureActive()
                    entry.value.bounds?.let { it.yMax >= top && it.yMin <= bottom } == true
                }
                (contents + missing).sortedBy { it.id }.map { it.value }
            }
        }
    }
    private var closedStrokeTiles: StrokeTileCache.ClosedTiles? = null
    private var closedStrokeTilesExpiry: Job? = null
    internal class InitialGeometry internal constructor(
        val noteId: String?, val strokes: Map<Stroke, LocalStrokeGeometry>,
    )
    private var initialGeometry = InitialGeometry(null, emptyMap())
    internal var closedTileDisk: ClosedStrokeTileDisk? = null
    internal var closedTileDiskWrite: Job? = null
        private set

    internal fun takeClosedStrokeTiles(): StrokeTileCache.ClosedTiles? {
        closedStrokeTilesExpiry?.cancel()
        closedStrokeTilesExpiry = null
        return closedStrokeTiles.also { closedStrokeTiles = null }
    }

    // Main exchanges these snapshots. Workers read the immutable recording map.
    internal fun initialGeometryFor(noteId: String): InitialGeometry? =
        initialGeometry.takeIf { it.noteId == noteId }

    internal fun retainInitialGeometry(previous: InitialGeometry, strokes: Map<Stroke, LocalStrokeGeometry>) {
        if (initialGeometry === previous && mutableWorkspace.value.current?.id == previous.noteId)
            initialGeometry = InitialGeometry(previous.noteId, strokes)
    }

    private fun cacheClosedStrokeTiles() {
        takeClosedStrokeTiles()
        val id = mutableWorkspace.value.current?.id ?: return
        if (edits.revision != openEditsRevision || mutableWorkspace.value.recovered) return
        val tiles = captureClosedStrokeTiles?.invoke(id) ?: return
        closedStrokeTiles = tiles
        val disk = closedTileDisk
        if (disk != null && InitialStrokeDrawing.needsPreparation(visibleStrokeEntries())) {
            closedTileDiskWrite?.cancel()
            closedTileDiskWrite = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { disk.write(tiles) }
        }
        closedStrokeTilesExpiry = viewModelScope.launch {
            delay(15_000)
            closedStrokeTiles = null
            closedStrokeTilesExpiry = null
        }
    }
    private fun clearClosedTileDisk() {
        val disk = closedTileDisk ?: return
        closedTileDiskWrite?.cancel()
        closedTileDiskWrite = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { disk.clear() }
    }
    // Listing notes does not require loading the native Ink brushes.
    private var pressureBrush: Brush? = null
    private var fixedWidthBrush: Brush? = null
    val brush: Brush get() = brushForPressure(true)

    init {
        edits.onChange = ::publish
        edits.onContentChange = { added, removed ->
            if (!restoring && !applyingRead) prefetchIdle.interaction()
            if (repository?.usesImmutable == true && !restoring && !applyingRead) {
                val version = ++strokeChangeVersion
                (added + removed).forEach { strokeChanges[it.id] = version }
            }
            canvasRevision++
            val selectedIds = selection.keys.toSet()
            removed.forEach { index.remove(it.id) }
            added.forEach { entry -> entry.value.bounds?.let { b ->
                index.add(entry.id, entry.value, StrokeIndex.Bounds(b.xMin, b.yMin, b.xMax, b.yMax))
            } }
            removed.forEach { if (it.id in selection) selection.remove(it.id) }
            added.filter { it.id in selectedIds }.forEach { selection[it.id] = it.value }
            refreshSelection()
        }
    }
    fun start(directory: File) {
        if (repository != null || starting) return
        storageDirectory = directory
        val clipboard = StrokeClipboard(directory)
        strokeClipboard = clipboard
        if (mergeCache == null) mergeCache = File(directory, "merge-reviews")
        starting = true
        beginWork(R.string.operation_loading_library, initializing = true)
        viewModelScope.launch {
            try {
                mutableClipboardAvailable.value = withContext(Dispatchers.IO) { clipboard.exists() }
                withContext(Dispatchers.IO) { notebookStorage?.initialize() }
                refreshStorageLocation()
                workMessage(R.string.operation_loading_settings)
                viewPositions = NoteViewPositions(File(directory, "view-positions"))
                positionSaves = SaveQueue(viewModelScope, batchMillis = 500) { (id, position) ->
                    withContext(Dispatchers.IO) { viewPositions!!.write(id, position) }
                }
                val libraryFile = LibraryPreferencesFile(File(directory, "library.hwp"))
                val colors = SavedColors(File(directory, "palette.hwp"))
                val preferencesFile = ToolPreferencesFile(File(directory, "tools.hwp"))
                val (files, settings) = withContext(Dispatchers.IO) {
                    val notes = notebookStorage?.noteFiles() ?: NoteFiles.open(File(directory, "notes"))
                    notes to Triple(readStartupSetting(libraryFile::read), readStartupSetting(colors::read),
                        readStartupSetting(preferencesFile::read))
                }
                val storage = notebookStorage
                repository = NoteRepository(files, persistDraft = storage?.let { it::writeDraft }) { action ->
                    storage?.write(action) ?: action()
                }
                conflictStore = NoteConflicts(files.directory, File(directory, "conflicts"),
                    remoteContains = { notebookStorage?.contains(it) == true }, ensure = { notebookStorage?.ensure(it) }, includeHistory = notebookStorage?.usesImmutable == true)
                val (librarySettings, paletteSettings, toolSettings) = settings
                mutableLibrary.value = librarySettings.fold(
                    onSuccess = { LibraryUi(it) },
                    onFailure = { LibraryUi(error = AppMessages.text(R.string.library_load_failed, it.localizedMessage)) },
                )
                librarySaves = SaveQueue(viewModelScope) { value -> withContext(Dispatchers.IO) {
                    notebookStorage?.write { libraryFile.write(value) } ?: libraryFile.write(value)
                } }
                launch { librarySaves!!.state.collect { state ->
                    settingsSavedIfIdle()
                    mutableLibrary.value = mutableLibrary.value.copy(saving = state.saving,
                        error = state.error?.let { AppMessages.text(R.string.library_save_failed, it) } ?: mutableLibrary.value.error?.takeIf { state.latest == 0L })
                } }
                paletteSettings.fold(
                    onSuccess = { savedPalettes = it; refreshPalette() },
                    onFailure = { mutablePalette.value = PaletteUi(error = AppMessages.text(R.string.palette_load_failed, it.localizedMessage)) },
                )
                paletteSaves = SaveQueue(viewModelScope) { values -> withContext(Dispatchers.IO) {
                    notebookStorage?.write { colors.write(values) } ?: colors.write(values)
                } }
                launch { paletteSaves!!.state.collect { state ->
                    settingsSavedIfIdle()
                    mutablePalette.value = mutablePalette.value.copy(saving = state.saving,
                        error = state.error?.let { AppMessages.text(R.string.palette_save_failed, it) } ?: mutablePalette.value.error?.takeIf { state.latest == 0L })
                } }
                applyPreferences(toolSettings.fold(
                    onSuccess = { ToolPreferencesUi(it) },
                    onFailure = { ToolPreferencesUi(error = AppMessages.text(R.string.widths_load_failed, it.localizedMessage)) },
                ))
                preferenceSaves = SaveQueue(viewModelScope) { value -> withContext(Dispatchers.IO) {
                    notebookStorage?.write { preferencesFile.write(value) } ?: preferencesFile.write(value)
                } }
                launch { preferenceSaves!!.state.collect { state ->
                    settingsSavedIfIdle()
                    mutablePreferences.value = mutablePreferences.value.copy(saving = state.saving,
                        error = state.error?.let { AppMessages.text(R.string.settings_save_failed, it) } ?: mutablePreferences.value.error?.takeIf { state.latest == 0L })
                } }
                previewSaves = SaveQueue(viewModelScope, batchMillis = 1000, debounce = true) { id -> withContext(Dispatchers.IO) {
                    repository!!.updatePreview(id)
                } }
                saves = SaveQueue(viewModelScope, batchMillis = 500) { request ->
                    withContext(Dispatchers.IO) {
                        val entries = request.entries.selected(request.changes.keys)
                        val refs = entries.map { StrokeRef(it.id, it.value.storageId) }
                        val snapshot = NoteSnapshot(NoteManifest(request.info, refs, request.nextId), entries, request.changes.keys)
                        repository!!.save(snapshot)
                    }
                    request.changes.forEach { (id, version) -> if (strokeChanges[id] == version) strokeChanges.remove(id) }
                    previewSaves?.request(request.info.id)
                }
                launch { saves!!.state.collect { state ->
                    mutableWorkspace.value = mutableWorkspace.value.copy(saving = state.saving, saveFailed = state.error != null,
                        error = if (state.error != null) AppMessages.text(R.string.save_failed, state.error) else mutableWorkspace.value.error?.takeUnless { mutableWorkspace.value.saveFailed })
                } }
                workMessage(R.string.operation_loading_library)
                refreshList()
                notebookStorage?.startBackground()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { fail(e) }
            finally { starting = false }
        }
    }
    private inline fun <T> readStartupSetting(read: () -> T): Result<T> = try {
        Result.success(read())
    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (e: Exception) { Result.failure(e) }

    private suspend fun refreshList(finishWork: Boolean = true) {
        val (listing, recovered) = withContext(Dispatchers.IO) {
            val listing = repository!!.listWithDeleted()
            listing to (notebookStorage?.recovered == true)
        }
        val (notes, deleted) = listing
        val before = mutableLibrary.value.value
        val locations = before.locations.filterKeys { it !in deleted }
        val orders = before.orders.mapValues { (folder, order) -> order.filter { it !in deleted && locations[it].orEmpty() == folder } }
        if (locations != before.locations || orders != before.orders) updateLibrary(before.copy(locations = locations, orders = orders))
        mutableWorkspace.value = mutableWorkspace.value.copy(notes = notes,
            working = if (finishWork) false else mutableWorkspace.value.working,
            initializing = !finishWork && mutableWorkspace.value.initializing,
            recovered = mutableWorkspace.value.recovered || recovered)
        refreshConflicts()
    }
    private suspend fun refreshRemoteLibrary(directory: File) {
        refreshStorageLocation()
        if (repository == null) return
        val revision = notebookStorage?.settingsRevision
        if (notebookStorage?.localSettingsEdited == false) {
            val settings = withContext(Dispatchers.IO) {
                Triple(LibraryPreferencesFile(File(directory, "library.hwp")).read(),
                    SavedColors(File(directory, "palette.hwp")).read(), ToolPreferencesFile(File(directory, "tools.hwp")).read())
            }
            // A settings gesture during IO keeps its newest in-memory value.
            if (notebookStorage?.localSettingsEdited == false && notebookStorage?.settingsRevision == revision) {
                mutableLibrary.value = mutableLibrary.value.copy(value = settings.first)
                savedPalettes = settings.second; refreshPalette()
                applyPreferences(mutablePreferences.value.copy(value = settings.third))
            }
        }
        refreshList(finishWork = false)
    }
    private fun settingsSavedIfIdle() {
        if (listOfNotNull(librarySaves?.state?.value, paletteSaves?.state?.value, preferenceSaves?.state?.value)
                .all { it.saved == it.latest }) notebookStorage?.settingsSaved()
    }
    internal fun refreshConflicts() {
        if (conflictScan?.isActive == true || mutableConflicts.value.opening || repository == null || mutableMergeReview.value.conflict != null) return
        val store = conflictStore ?: return
        val directory = storageDirectory ?: return
        val tree = notebookStorage?.uri
        conflictScan = viewModelScope.launch {
            try {
                val items = withContext(Dispatchers.IO) {
                    val pending = File(directory, ".notes-incoming/notes").listFiles().orEmpty()
                        .filter { it.isFile && it.extension == "misq" }.map { ConflictSource(it) }
                    store.scan(pending)
                }
                if (notebookStorage?.uri == tree) {
                    // The editor's current document is handled on the main thread after saving it.
                    val remaining = mutableListOf<NoteConflict>()
                    var changed = false
                    for (item in items) {
                        if (mutableWorkspace.value.current?.id == item.noteId || mutableWorkspace.value.working) {
                            remaining += item
                        } else {
                            val canMerge = withContext(Dispatchers.IO) {
                                notebookStorage?.hasDraft(item.noteId) != true && store.canAutoMerge(item)
                            }
                            // A read-only poll must never flash the full-screen busy overlay.
                            // Recheck UI state after IO so opening a note cannot race a rewrite.
                            if (!canMerge || mutableWorkspace.value.current?.id == item.noteId || mutableWorkspace.value.working ||
                                mutableConflicts.value.opening || mutableMergeReview.value.conflict != null) {
                                remaining += item
                                continue
                            }
                            beginWork(clearError = false)
                            val merged = try { withContext(Dispatchers.IO) { repository!!.autoMergeConflict(store, item) } }
                            finally { mutableWorkspace.value = mutableWorkspace.value.copy(working = false) }
                            if (merged == null) remaining += item else changed = true
                        }
                    }
                    if (changed || (items + mutableConflicts.value.items).any { it.provisional }) {
                        val notes = withContext(Dispatchers.IO) { repository!!.list() }
                        mutableWorkspace.value = mutableWorkspace.value.copy(notes = notes)
                    }
                    mutableConflicts.value = mutableConflicts.value.copy(items = remaining, error = null)
                    val current = mutableWorkspace.value.current?.id
                    val candidate = remaining.firstOrNull { it.noteId == current }
                    if (candidate != null && !mutableUi.value.busy && !mutableWorkspace.value.working && !closing &&
                        withContext(Dispatchers.IO) { notebookStorage?.hasDraft(candidate.noteId) != true && store.canAutoMerge(candidate) }) {
                        beginMerge(candidate, listOf(candidate), automatically = true)
                    }
                }
            } catch (e: Exception) {
                mutableConflicts.value = mutableConflicts.value.copy(error = e.localizedMessage ?: AppMessages.text(R.string.operation_failed))
            }
        }
    }
    internal fun openConflict(conflict: NoteConflict) {
        if (mutableWorkspace.value.working || mutableUi.value.busy || closing || mutableConflicts.value.opening) return
        val store = conflictStore ?: return
        mutableConflicts.value = mutableConflicts.value.copy(opening = true, error = null)
        beginWork(R.string.saving, clearError = false)
        viewModelScope.launch {
            try {
                conflictScan?.join()
                flushCurrentEdits()
                workMessage(R.string.loading_note)
                val title = AppMessages.text(R.string.conflict_copy_title, conflict.title)
                val loaded = withContext(Dispatchers.IO) {
                    notebookStorage?.finishEditSession()
                    val manifest = repository!!.copyConflict(store, conflict, title)
                    repository!!.load(manifest.info.id).also { store.markOpened(conflict, manifest.info.id) }
                }
                workMessage(R.string.operation_preparing_note)
                enter(loaded)
                mutableConflicts.value = mutableConflicts.value.copy(items = mutableConflicts.value.items.filterNot { it.key == conflict.key }, opening = false)
            } catch (e: Exception) {
                mutableWorkspace.value = mutableWorkspace.value.copy(working = false)
                mutableConflicts.value = mutableConflicts.value.copy(opening = false, error = e.localizedMessage ?: AppMessages.text(R.string.operation_failed))
            }
        }
    }
    internal fun beginMerge(conflict: NoteConflict, selectedVersions: List<NoteConflict>? = null, automatically: Boolean = false) {
        if (mutableUi.value.busy || mutableWorkspace.value.working || mutableConflicts.value.opening) return
        val store = conflictStore ?: return
        val cache = mergeCache ?: return
        val token = ++mergeToken
        mutableMergeReview.value = MergeReviewUi(conflict, loading = true)
        mutableConflicts.value = mutableConflicts.value.copy(opening = true)
        mergeJob = viewModelScope.launch {
            var prepared: MergeReviewSession? = null
            try {
                conflictScan?.join()
                if (mutableWorkspace.value.current != null) {
                    val revision = edits.revision
                    flushCurrentEdits()
                    check(!mutableUi.value.busy && edits.revision == revision) { AppMessages.text(R.string.wait_note) }
                }
                val provisional = withContext(Dispatchers.IO) {
                    if (automatically && notebookStorage?.hasDraft(conflict.noteId) == true) return@withContext null
                    if (!automatically) notebookStorage?.finishEditSession()
                    repository!!.prepareMergePrimary(conflict.noteId)
                    store.missingWorkingCopy(conflict.noteId)
                } ?: run {
                    mutableMergeReview.value = MergeReviewUi()
                    return@launch
                }
                val available = (listOf(conflict) + mutableConflicts.value.items.filter { it.noteId == conflict.noteId }).distinctBy { it.key }.map { it.copy(provisional = provisional) }
                val latest = available.minWith(conflictVersionOrder)
                val base = if (provisional) latest else conflict.copy(provisional = false)
                val versions = if (provisional) listOf(base) + (selectedVersions?.map { it.copy(provisional = provisional) } ?: available).filter { it.key != base.key }
                    else selectedVersions?.map { it.copy(provisional = false) } ?: available
                require(versions.isNotEmpty() && versions.all { it.noteId == conflict.noteId })
                if (versions.size > (if (provisional) 4 else 3)) {
                    mutableMergeReview.value = MergeReviewUi(base, candidates = if (provisional) versions.drop(1) else versions)
                    return@launch
                }
                mutableMergeReview.value = mutableMergeReview.value.copy(saving = true)
                var deferred = false
                val automatic = if (!provisional && versions.size == 1) withContext(Dispatchers.IO) {
                    if (notebookStorage?.hasDraft(conflict.noteId) == true) {
                        check(automatically) { AppMessages.text(R.string.conflict_version_changed) }
                        deferred = true
                        return@withContext null
                    }
                    repository!!.autoMergeConflict(store, conflict)?.let { repository!!.load(it.info.id) }
                } else null
                if (deferred) {
                    mutableMergeReview.value = MergeReviewUi()
                    return@launch
                }
                if (automatic != null) {
                    if (mutableWorkspace.value.current?.id == automatic.manifest.info.id) {
                        check(!edits.busy)
                        val existing = edits.snapshot().associateBy { it.id }
                        check(automatic.entries.filter { it.id in existing }.all { existing.getValue(it.id).value.storageId == it.value.storageId })
                        restoring = true
                        try { edits.appendExternal(automatic.entries.filter { it.id !in existing }, automatic.manifest.nextId) }
                        finally { restoring = false }
                        mutableWorkspace.value = mutableWorkspace.value.copy(current = automatic.manifest.info)
                        lastRevision = edits.revision
                        lastStamp = SaveStamp(automatic.manifest.info.id, edits.revision, penColor, penSize, automatic.manifest.info.paper)
                        publish()
                    }
                    mutableWorkspace.value = mutableWorkspace.value.copy(notes = withContext(Dispatchers.IO) { repository!!.list() })
                    mutableConflicts.value = mutableConflicts.value.copy(items = mutableConflicts.value.items.filterNot { it.key == conflict.key })
                    mutableMergeReview.value = MergeReviewUi()
                    return@launch
                }
                mutableMergeReview.value = mutableMergeReview.value.copy(saving = false)
                withContext(Dispatchers.IO) {
                    val sources = versions.map { store.mergeSources(it, base.takeIf { provisional }) }
                    val files = if (provisional) (listOf(sources.first().first) + sources.map { it.second }.filter { it != sources.first().first })
                        .let { if (it.size == 1) it + it.first() else it }
                        else listOf(sources.first().first) + sources.map { it.second }
                    prepared = MergeReviewSession.prepareAll(versions, files, cache)
                }
                if (token == mergeToken) {
                    mutableMergeReview.value = MergeReviewUi(conflict, session = prepared)
                    prepared = null
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                if (token == mergeToken) mutableMergeReview.value = MergeReviewUi(conflict, error = e.localizedMessage ?: AppMessages.text(R.string.operation_failed))
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { prepared?.close() }
                if (token == mergeToken) mutableConflicts.value = mutableConflicts.value.copy(opening = false)
            }
        }
    }
    internal fun dismissMerge() {
        if (mutableMergeReview.value.saving) return
        mergeToken++; mergeJob?.cancel()
        val session = mutableMergeReview.value.session
        mutableMergeReview.value = MergeReviewUi()
        mutableConflicts.value = mutableConflicts.value.copy(opening = false)
        if (session != null) viewModelScope.launch(Dispatchers.IO) { session.close() }
    }
    internal fun selectMergeCandidates(keys: Set<String>) {
        val candidates = mutableMergeReview.value.candidates
        if (keys.size != 3 || mutableConflicts.value.opening || mutableMergeReview.value.saving) return
        val selected = candidates.filter { it.key in keys }
        if (selected.size == 3) beginMerge(mutableMergeReview.value.conflict?.takeIf { it.provisional } ?: selected.first(), selected)
    }
    internal fun saveResolvedMerge(strength: MergeStrength, decisions: Map<String, Set<Int>>) {
        val session = mutableMergeReview.value.session ?: return
        if (mutableMergeReview.value.saving || !session.multiPlan.complete(strength, decisions)) return
        mutableMergeReview.value = mutableMergeReview.value.copy(saving = true, error = null)
        val title = session.multiPlan.title(strength, decisions)
        viewModelScope.launch {
            try {
                flushCurrentEdits()
                val loaded = withContext(Dispatchers.IO) {
                    check(notebookStorage?.hasDraft(session.conflicts.first().noteId) != true) {
                        AppMessages.text(R.string.conflict_version_changed)
                    }
                    notebookStorage?.finishEditSession()
                    val manifest = repository!!.saveMerge(session.conflicts.map { it.file }) { session.saveResolved(it, strength, decisions, title) }
                    repository!!.load(manifest.info.id).also { session.conflicts.forEach { conflict -> conflictStore!!.markOpened(conflict, manifest.info.id) } }
                }
                enter(loaded)
                val handled = session.conflicts.map { it.key }.toSet()
                mutableConflicts.value = mutableConflicts.value.copy(items = mutableConflicts.value.items.filterNot { it.key in handled })
                mutableMergeReview.value = MergeReviewUi()
                withContext(Dispatchers.IO) { session.close() }
            } catch (e: Exception) {
                mutableMergeReview.value = mutableMergeReview.value.copy(saving = false, error = e.localizedMessage ?: AppMessages.text(R.string.operation_failed))
            }
        }
    }
    override fun onCleared() {
        takeClosedStrokeTiles()
        initialGeometry = InitialGeometry(null, emptyMap())
        mergeJob?.cancel(); mutableMergeReview.value.session?.close()
        super.onCleared()
    }
    internal fun changeStorage(uri: android.net.Uri?) {
        if (mutableWorkspace.value.working || mutableWorkspace.value.current != null) return
        val storage = notebookStorage ?: return
        takeClosedStrokeTiles()
        initialGeometry = InitialGeometry(null, emptyMap())
        clearClosedTileDisk()
        beginWork(R.string.saving)
        viewModelScope.launch {
            try {
                librarySaves?.let { check(it.await(it.state.value.latest) || uri == null) { AppMessages.text(R.string.wait_library) } }
                saves?.let { check(it.flush() || uri == null) { AppMessages.text(R.string.wait_note) } }
                paletteSaves?.let { check(it.await(it.state.value.latest) || uri == null) { AppMessages.text(R.string.wait_palette) } }
                preferenceSaves?.let { check(it.await(it.state.value.latest) || uri == null) { AppMessages.text(R.string.wait_pen) } }
                if (uri != null && !storage.blockedByRemoteChange) check(storage.awaitSync()) { AppMessages.text(R.string.wait_note) }
                workMessage(R.string.operation_changing_storage)
                withContext(Dispatchers.IO) { storage.change(uri) }
                workMessage(R.string.operation_loading_library)
                if (storage.recovered) mutableWorkspace.value = mutableWorkspace.value.copy(recovered = true)
                refreshStorageLocation()
                if (uri == null) {
                    librarySaves?.let { queue -> if (queue.state.value.error != null) {
                        queue.retry(); check(queue.await(queue.state.value.latest)) { AppMessages.text(R.string.retry_library) }
                    } }
                    saves?.let { queue -> if (queue.state.value.error != null) {
                        queue.retry(); check(queue.flush()) { AppMessages.text(R.string.retry_note) }
                    } }
                    paletteSaves?.let { queue -> if (queue.state.value.error != null) {
                        queue.retry(); check(queue.await(queue.state.value.latest)) { AppMessages.text(R.string.retry_palette) }
                    } }
                    preferenceSaves?.let { queue -> if (queue.state.value.error != null) {
                        queue.retry(); check(queue.await(queue.state.value.latest)) { AppMessages.text(R.string.retry_pen) }
                    } }
                }
                if (repository == null) { mutableWorkspace.value = mutableWorkspace.value.copy(working = false); storageDirectory?.let(::start) }
                else {
                    val value = withContext(Dispatchers.IO) { LibraryPreferencesFile(File(storageDirectory!!, "library.hwp")).read() }
                    mutableLibrary.value = mutableLibrary.value.copy(value = value)
                    val imported = withContext(Dispatchers.IO) { SavedColors(File(storageDirectory!!, "palette.hwp")).read() to ToolPreferencesFile(File(storageDirectory!!, "tools.hwp")).read() }
                    savedPalettes = imported.first; refreshPalette()
                    applyPreferences(mutablePreferences.value.copy(value = imported.second))
                    refreshList()
                }
            } catch (e: Exception) { fail(e) }
        }
    }
    internal fun resolveStorageSettings(id: String) {
        val storage = notebookStorage ?: return; val directory = storageDirectory ?: return
        if (mutableWorkspace.value.working || mutableWorkspace.value.current != null) return
        beginWork(R.string.saving)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    storage.resolveSettingsVersion(id)
                    savedPalettes = SavedColors(File(directory, "palette.hwp")).read()
                }
                mutableLibrary.value = LibraryUi(withContext(Dispatchers.IO) { LibraryPreferencesFile(File(directory, "library.hwp")).read() })
                val tools = withContext(Dispatchers.IO) { ToolPreferencesFile(File(directory, "tools.hwp")).read() }
                applyPreferences(ToolPreferencesUi(tools))
                refreshPalette(); refreshStorageLocation(); refreshList()
            } catch (e: Exception) { fail(e) }
        }
    }
    fun createNote(title: String, folder: String? = null) {
        if (mutableWorkspace.value.working || repository == null) return
        beginWork(R.string.saving)
        viewModelScope.launch {
            var created = false
            try {
                flushCurrentEdits()
                val manifest = withContext(Dispatchers.IO) {
                    notebookStorage?.finishEditSession()
                    repository!!.create(title.trim().ifEmpty { AppMessages.text(R.string.untitled) }, mutableLibrary.value.value.paper)
                }
                created = true
                if (folder != null) {
                    updateLibrary(mutableLibrary.value.value.moved(manifest.info.id, folder))
                    librarySaves?.let { check(it.await(it.state.value.latest)) { AppMessages.text(R.string.folder_save_failed) } }
                }
                workMessage(R.string.operation_preparing_note)
                enter(LoadedNote(manifest, emptyList(), false))
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                if (created) withContext(Dispatchers.IO) {
                    try { notebookStorage?.finishEditSession() }
                    catch (saveError: Exception) { e.addSuppressed(saveError) }
                }
                fail(e)
            }
        }
    }
    fun openNote(id: String) {
        if (mutableWorkspace.value.working || repository == null) return
        openingDiskTiles = null
        if (initialGeometry.noteId != id) initialGeometry = InitialGeometry(id, emptyMap())
        stopBackgroundLoading(); regionJob?.cancel()
        beginWork(R.string.loading_note)
        val viewportSize = if (viewport.width > 1f) viewport.width to viewport.height else initialViewportSize
        val aspect = viewportSize.second / viewportSize.first
        val disk = closedTileDisk
        viewModelScope.launch {
            try {
                flushCurrentEdits()
                try {
                    val previous = mutableWorkspace.value.current?.id
                    val (loaded, position) = withContext(Dispatchers.IO) {
                        if (previous != id && notebookStorage?.hasDraft(id) != true) notebookStorage?.finishEditSession()
                        notebookStorage?.keepOpen(id)
                        val position = viewPositions?.read(id)
                        val loaded = repository!!.loadVisible(id, aspect, position, viewportSize,
                            if (disk?.mightHaveFrame(id) == true) {
                                { info, viewport, bottom, records ->
                                    val key = StrokeTileCache.verifiedContentId(records)
                                    if (key != null) {
                                        val identities = records.map { StrokeTileCache.StrokeIdentity(it.ref.id, it.ref.storageId) }
                                        val frame = disk.readPreview(id, key, viewport, bottom, identities)
                                        if (frame != null) mutableOpeningNotePreview.value = OpeningNotePreview(info.paper, frame)
                                    }
                                }
                            } else null)
                        loaded to position
                    }
                    openingDiskTiles = mutableOpeningNotePreview.value?.frame
                    workMessage(R.string.operation_preparing_note)
                    enter(loaded, position)
                } finally {
                    val active = mutableWorkspace.value.current?.id
                    if (active != id) withContext(NonCancellable + Dispatchers.IO) { notebookStorage?.keepOpen(active) }
                }
            }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { fail(e); startBackgroundLoading() }
            finally { mutableOpeningNotePreview.value = null }
        }
    }
    private fun enter(note: LoadedNote, position: ViewPosition? = null) {
        if (mutableWorkspace.value.current?.id != note.manifest.info.id) detachedStrokeTiles = null
        if (initialGeometry.noteId != note.manifest.info.id)
            initialGeometry = InitialGeometry(note.manifest.info.id, emptyMap())
        stopBackgroundLoading()
        spacePrepareJob?.cancel(); spacePrepareJob = null
        spacePrefetchJob?.cancel(); spacePrefetchJob = null
        insertingSpace = false; spaceInsertionY = null
        prefetchIdle.interaction()
        regionRun++
        regionJob?.cancel()
        lazyBase = note.manifest.takeIf { note.partial }
        strokeChanges.clear()
        lazyBottom = note.contentBottom
        hydrated.clear(); hydrated.addAll(note.entries.map { it.id })
        hydratingAll = false; regionLoading = false; regionFailed = false; regionTop = Float.NaN; regionBottom = Float.NaN
        notebookStorage?.keepOpen(note.manifest.info.id)
        restoring = true
        resetButton()
        viewport.restore(position ?: note.manifest.info.position)
        lastPosition = note.manifest.info.id to viewport.position
        clearSelection()
        penColor = note.manifest.info.color; penSize = PenStyle.displayWidth(note.manifest.info.size)
        paletteTool = EditorTool.PEN; refreshPalette()
        mutableUi.value = EditorUi(color = penColor, size = penSize)
        refreshBrushes()
        edits.restore(note.entries, note.manifest.nextId)
        openEditsRevision = edits.revision
        openingPreviewRevision = note.immutableRevisionId.takeUnless { note.recovered }
        lastRevision = edits.revision
        mutableWorkspace.value = mutableWorkspace.value.copy(current = note.manifest.info, working = false, error = null, recovered = note.recovered)
        lastStamp = if (note.recovered) null else SaveStamp(note.manifest.info.id, edits.revision, mutableUi.value.color, mutableUi.value.size, note.manifest.info.paper)
        lastGeneration = null
        restoring = false
        publish()
        startBackgroundLoading()
    }
    fun closeNote() {
        if (mutableWorkspace.value.working) return
        openingDiskTiles = null
        detachedStrokeTiles = null
        saveViewportPosition()
        closing = true
        stopBackgroundLoading()
        spacePrepareJob?.cancel(); spacePrepareJob = null
        spacePrefetchJob?.cancel(); spacePrefetchJob = null
        regionJob?.cancel()
        beginWork(R.string.saving, clearError = false)
        viewModelScope.launch {
            try {
                check(!edits.busy && !selectionWorking && !selectionGesture) { AppMessages.text(R.string.wait_stroke_back) }
                val generation = enqueueSave(force = true, allowClosing = true)
                if (generation != null && !saves!!.flush(generation)) {
                    mutableWorkspace.value = mutableWorkspace.value.copy(working = false)
                    closing = false
                    startBackgroundLoading()
                    return@launch
                }
                check(positionSaves?.flush() != false) { AppMessages.text(R.string.wait_note) }
                preferenceSaves?.let { queue -> if (queue.state.value.latest > 0) queue.flush() }
                paletteSaves?.let { queue -> if (queue.state.value.latest > 0) queue.flush() }
                // Local queues are durable now; external publication continues independently.
                workMessage(R.string.operation_loading_library)
                val geometryAtClose = initialGeometry
                val keepGeometry = withContext(Dispatchers.IO) {
                    notebookStorage?.finishEditSession()
                    notebookStorage?.keepOpen(null)
                    val noteId = geometryAtClose.noteId
                    noteId != null && geometryAtClose.strokes.isNotEmpty() &&
                        repository?.retainsDecodedStrokes(noteId, geometryAtClose.strokes.keys) == true
                }
                // A closed bitmap cache can outlive the editor. Keep native geometry only when
                // the repository already retains the exact source strokes under its own budget.
                if (!keepGeometry || initialGeometry !== geometryAtClose)
                    initialGeometry = InitialGeometry(null, emptyMap())
                cacheClosedStrokeTiles()
                restoring = true
                mutableWorkspace.value = mutableWorkspace.value.copy(current = null, recovered = false)
                regionJob?.cancel()
                lazyBase = null; hydrated.clear(); hydratingAll = false; regionLoading = false; regionFailed = false
        insertingSpace = false; spaceInsertionY = null
                closing = false
                edits.restore(emptyList()); restoring = false
                refreshList()
            } catch (e: Exception) { restoring = false; closing = false; fail(e); startBackgroundLoading() }
        }
    }
    fun renameNote(id: String, title: String) = listAction { repository!!.rename(id, title.trim().ifEmpty { AppMessages.text(R.string.untitled) }) }
    fun deleteNote(id: String) = listAction(clearTileDisk = true) { repository!!.delete(id) }
    private fun listAction(clearTileDisk: Boolean = false, action: () -> Unit) {
        if (mutableWorkspace.value.working || mutableWorkspace.value.current != null) return
        takeClosedStrokeTiles()
        if (clearTileDisk) {
            initialGeometry = InitialGeometry(null, emptyMap())
            clearClosedTileDisk()
        }
        beginWork(R.string.saving)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                workMessage(R.string.operation_loading_library)
                refreshList()
            } catch (e: Exception) { fail(e) }
        }
    }
    private fun beginWork(message: Int = R.string.operation_processing, clearError: Boolean = true,
        initializing: Boolean = mutableWorkspace.value.initializing) {
        mutableWorkspace.value = mutableWorkspace.value.copy(working = true, error = if (clearError) null else mutableWorkspace.value.error,
            workingMessage = message, initializing = initializing)
    }
    private fun workMessage(message: Int) {
        mutableWorkspace.value = mutableWorkspace.value.copy(
            workingMessage = message)
    }
    private fun fail(e: Exception) {
        mutableWorkspace.value = mutableWorkspace.value.copy(working = false, initializing = false,
            error = e.localizedMessage ?: AppMessages.text(R.string.operation_failed))
    }
    fun clearError() { mutableWorkspace.value = mutableWorkspace.value.copy(error = null, recovered = false) }
    fun retrySave() {
        viewModelScope.launch {
            try { withContext(Dispatchers.IO) { notebookStorage?.retryPending() }; enqueueSave(force = true); requestVisibleRegion(); startBackgroundLoading() }
            catch (e: Exception) { fail(e) }
        }
    }
    fun retry() {
        if (mutableWorkspace.value.current != null) retrySave()
        else if (mutableWorkspace.value.working) return
        else if (repository == null) storageDirectory?.let(::start)
        else {
            beginWork()
            viewModelScope.launch { try { withContext(Dispatchers.IO) { notebookStorage?.retryPending() }; refreshList() } catch (e: Exception) { fail(e) } }
        }
    }
    fun viewportChanged() { updateViewportOverlay(); saveViewportPosition() }
    private fun saveViewportPosition() {
        val id = mutableWorkspace.value.current?.id ?: return
        val queue = positionSaves ?: return
        if (restoring || closing || mutableWorkspace.value.working) return
        val value = id to viewport.position
        if (value == lastPosition && queue.state.value.error == null) return
        lastPosition = value
        queue.request(value)
    }
    internal fun moveViewportFromPreview(left: Float, top: Float) {
        if (mutableUi.value.busy || mutableWorkspace.value.working || !left.isFinite() || !top.isFinite()) return
        viewport.restore(viewport.position.copy(left = left.coerceAtLeast(0f), top = top.coerceAtLeast(0f)))
        updateViewportOverlay()
        onCanvasChange?.invoke()
    }
    internal fun transformViewport(oldX: Float, oldY: Float, newX: Float, newY: Float, factor: Float) {
        val zoom = viewport.position.zoom
        viewport.transform(oldX, oldY, newX, newY, factor)
        if (viewport.position.zoom != zoom) { clearSelection(); mutableZoomInteraction.value++ }
    }
    fun fitWidth() {
        val zoom = viewport.position.zoom
        viewport.fitWidth()
        if (viewport.position.zoom != zoom) { clearSelection(); mutableZoomInteraction.value++ }
        onCanvasChange?.invoke(); viewportChanged()
    }
    internal fun visibleStrokeEntries(): List<Pair<Long, EditorStroke>> {
        val visible = index.query(StrokeIndex.Bounds(viewport.position.left, viewport.position.top, viewport.right, viewport.bottom))
        if (selection.isEmpty()) return visible
        if (insertingSpace) {
            val shifted = index.query(StrokeIndex.Bounds(viewport.position.left, viewport.position.top - selectionOffset.y,
                viewport.right, viewport.bottom - selectionOffset.y)).filter { it.first in selection }
            return (visible + shifted).distinctBy { it.first }.sortedBy { it.first }
        }
        return (visible + selection.map { it.key to it.value }).distinctBy { it.first }.sortedBy { it.first }
    }
    internal fun cachedStrokeEntries(mode: StrokeCacheMode): List<Pair<Long, EditorStroke>> = when (mode) {
        StrokeCacheMode.ALL -> edits.snapshot().map { it.id to it.value }
        StrokeCacheMode.NEARBY -> {
            val height = viewport.bottom - viewport.position.top
            index.query(StrokeIndex.Bounds(viewport.position.left, (viewport.position.top - height).coerceAtLeast(0f),
                viewport.right, viewport.bottom + height))
        }
        else -> visibleStrokeEntries()
    }
    internal val selectionComputing get() = selectionWorking
    private suspend fun flushCurrentEdits() {
        if (mutableWorkspace.value.current == null) return
        check(!mutableUi.value.busy) { AppMessages.text(R.string.wait_note) }
        val generation = enqueueSave(force = true)
        check(generation == null || saves!!.flush(generation)) { AppMessages.text(R.string.wait_note) }
    }
    private fun enqueueSave(force: Boolean = false, allowClosing: Boolean = false): Long? {
        val queue = saves ?: return null
        val info = mutableWorkspace.value.current ?: return null
        if (restoring || (closing && !allowClosing) || edits.busy || (!force && lastRevision == edits.revision)) return null
        saveViewportPosition()
        val stamp = SaveStamp(info.id, edits.revision, penColor, penSize, info.paper)
        if (stamp == lastStamp && queue.state.value.error == null) return if (force) lastGeneration else null
        val entries = edits.indexedSnapshot()
        val updated = info.copy(updatedAt = System.currentTimeMillis(), position = viewport.position,
            color = penColor, size = PenStyle.brushWidth(penSize))
        mutableWorkspace.value = mutableWorkspace.value.copy(current = updated, saving = true)
        lastRevision = edits.revision
        lastStamp = stamp
        return queue.request(PendingSave(updated, edits.nextEntryId, entries, strokeChanges.toMap())).also { lastGeneration = it }
    }

    internal suspend fun importDocument(context: android.content.Context, uri: android.net.Uri, noteId: String,
        selectPages: suspend (Int) -> List<Int> = { (0 until it).toList() }, onCommit: () -> Unit = {}) {
        check(!mutableUi.value.busy && !mutableWorkspace.value.working)
        val note = checkNotNull(mutableWorkspace.value.current)
        check(note.id == noteId)
        val images = withContext(Dispatchers.IO) { EmbeddedImages.read(context.applicationContext, uri, selectPages) }
        currentCoroutineContext().ensureActive()
        check(mutableWorkspace.value.current?.id == note.id && !edits.busy && !selectionWorking)
        clearSelection()
        val top = maxOf(viewport.position.top, if (edits.snapshot().isEmpty() && lazyBase == null) 0f else contentBottom + 24f)
        var y = top
        val content = images.map { data ->
            val height = Viewport.WIDTH * data.height / data.width
            EditorStroke(ImageRecord(data, 0f, y, Viewport.WIDTH, height)).also { y += height + 24f }
        }
        onCommit()
        edits.addAll(content)
        viewport.restore(ViewPosition(top = top))
        updateViewportOverlay(); onCanvasChange?.invoke()
        val generation = enqueueSave(force = true)
        withContext(NonCancellable) {
            check(generation != null && checkNotNull(saves).flush(generation)) { AppMessages.text(R.string.import_save_failed) }
        }
    }

    fun chooseTool(tool: EditorTool) {
        if (mutableUi.value.busy) return
        val prefs = mutablePreferences.value.value
        mutableUi.value = when (tool) {
            EditorTool.PEN -> mutableUi.value.copy(tool = tool, color = penColor, size = penSize)
            EditorTool.HIGHLIGHTER -> mutableUi.value.copy(tool = tool, color = prefs.highlighterColor, size = prefs.highlighterSize.toFloat())
            EditorTool.ERASER -> mutableUi.value.copy(tool = tool, size = prefs.eraserSize.toFloat())
            else -> mutableUi.value.copy(tool = tool)
        }
        if (tool == EditorTool.PEN || tool == EditorTool.HIGHLIGHTER) { paletteTool = tool; refreshPalette() }
        refreshBrushes()
        onCanvasChange?.invoke()
    }
    fun style(color: Int = mutableUi.value.color, size: Float = mutableUi.value.size) {
        if (!mutableUi.value.busy && mutableUi.value.tool == EditorTool.ERASER) {
            val width = PenStyle.width(size)
            mutableUi.value = mutableUi.value.copy(size = width)
            updatePreferences(mutablePreferences.value.value.copy(eraserSize = width.toInt()))
            onCanvasChange?.invoke(); return
        }
        if (mutableUi.value.busy || mutableUi.value.tool !in listOf(EditorTool.PEN, EditorTool.HIGHLIGHTER)) return
        mutableUi.value = mutableUi.value.copy(color = color, size = PenStyle.width(size))
        if (mutableUi.value.tool == EditorTool.PEN) { penColor = color; penSize = mutableUi.value.size }
        else updatePreferences(mutablePreferences.value.value.copy(highlighterColor = color, highlighterSize = mutableUi.value.size.toInt()))
        refreshBrushes()
        enqueueSave(force = true)
    }
    internal fun chooseRgb(rgb: Int) = style(color = PenStyle.withRgb(mutableUi.value.color, rgb))
    internal fun transparency(percent: Int) = style(color = PenStyle.withTransparency(mutableUi.value.color, percent))
    internal fun saveColor(rgb: Int) {
        val colors = (mutablePalette.value.colors + PenStyle.rgb(rgb)).distinct()
        updatePalette(colors)
    }
    internal fun removeColor(rgb: Int) {
        val colors = mutablePalette.value.colors - PenStyle.rgb(rgb)
        updatePalette(colors)
    }
    private fun updatePalette(colors: List<Int>) {
        notebookStorage?.settingsEdited()
        savedPalettes = if (paletteTool == EditorTool.HIGHLIGHTER) savedPalettes.copy(highlighter = colors) else savedPalettes.copy(pen = colors)
        refreshPalette(); paletteSaves?.request(savedPalettes)
    }
    private fun refreshPalette() {
        mutablePalette.value = mutablePalette.value.copy(colors = if (paletteTool == EditorTool.HIGHLIGHTER) savedPalettes.highlighter else savedPalettes.pen)
    }
    internal fun retryPalette() { paletteSaves?.request(savedPalettes) }
    internal fun saveWidth(slot: Int, width: Int) {
        require(slot in 0..2 && width in 1..50)
        val prefs = mutablePreferences.value.value
        val widths = prefs.widthsFor(mutableUi.value.tool).mapIndexed { i, old -> if (i == slot) width else old }
        val updated = when (mutableUi.value.tool) {
            EditorTool.PEN -> prefs.copy(widths = widths)
            EditorTool.HIGHLIGHTER -> prefs.copy(highlighterWidths = widths)
            EditorTool.ERASER -> prefs.copy(eraserWidths = widths)
            EditorTool.LASSO -> return
        }
        updatePreferences(updated)
    }
    internal fun pressureCurve(curve: PressureCurve) {
        if (mutableUi.value.busy) return
        updatePreferences(mutablePreferences.value.value.copy(pressureCurve = curve))
        refreshBrushes()
    }
    internal fun drawShapes(enabled: Boolean) = updatePreferences(mutablePreferences.value.value.copy(drawShapes = enabled))
    internal fun snapShapes(enabled: Boolean) = updatePreferences(mutablePreferences.value.value.copy(snapShapes = enabled))
    internal fun underlineMark(tool: EditorTool, enabled: Boolean) {
        val prefs = mutablePreferences.value.value
        val updated = when (tool) {
            EditorTool.PEN -> prefs.copy(penUnderlineMark = enabled)
            EditorTool.HIGHLIGHTER -> prefs.copy(highlighterUnderlineMark = enabled)
            else -> return
        }
        updatePreferences(updated)
    }
    internal fun toolOrder(order: List<EditorTool>) = updatePreferences(mutablePreferences.value.value.copy(toolOrder = order))
    internal fun notePaper(paper: NotePaper) {
        val info = mutableWorkspace.value.current ?: return
        mutableWorkspace.value = mutableWorkspace.value.copy(current = info.copy(paper = paper))
        onCanvasChange?.invoke(); enqueueSave(force = true)
    }
    internal fun defaultPaper(paper: NotePaper) = updateLibrary(mutableLibrary.value.value.copy(paper = paper))
    internal fun suppressPenGestures(enabled: Boolean) = updateLibrary(mutableLibrary.value.value.copy(suppressPenGestures = enabled))
    internal fun listGrid(grid: Boolean) = updateLibrary(mutableLibrary.value.value.copy(grid = grid))
    internal fun listViewMode(grid: Boolean, compactGrid: Boolean = mutableLibrary.value.value.compactGrid) {
        val before = mutableLibrary.value.value
        val after = before.copy(grid = grid, compactGrid = compactGrid)
        if (after != before) updateLibrary(after)
    }
    internal fun gridColumnsPortrait(columns: Int) =
        updateLibrary(mutableLibrary.value.value.copy(gridColumnsPortrait = columns.coerceIn(GRID_COLUMNS_RANGE)))
    internal fun gridColumnsLandscape(columns: Int) =
        updateLibrary(mutableLibrary.value.value.copy(gridColumnsLandscape = columns.coerceIn(GRID_COLUMNS_RANGE)))
    internal fun previewOnRight(right: Boolean) = updateLibrary(mutableLibrary.value.value.copy(previewOnRight = right))
    internal fun previewLayout(widthDp: Float, position: Float) {
        val before = mutableLibrary.value.value
        val after = before.copy(previewWidthDp = widthDp, previewHandlePosition = position)
        if (after != before) updateLibrary(after)
    }
    internal suspend fun previewStarIndex(noteId: String): List<PreviewStarMark>? {
        val revision = openingPreviewRevision ?: return null
        if (mutableWorkspace.value.current?.id != noteId || mutableWorkspace.value.recovered) return null
        val key = noteId to revision
        previewStarIndexMemory?.takeIf { it.first == key }?.let { return it.second }
        return previewStarIndexMutex.withLock {
            previewStarIndexMemory?.takeIf { it.first == key }?.let { return@withLock it.second }
            val disk = previewStarIndexDisk ?: return@withLock null
            try {
                val cached = disk.read(noteId, revision)
                if (cached != null) {
                    previewStarIndexMemory = key to cached
                    return@withLock cached
                }
                val scanned = withContext(Dispatchers.IO) {
                    repository?.loadPreviewStarIndex(noteId, revision)
                }?.second ?: return@withLock null
                disk.write(noteId, revision, scanned)
                previewStarIndexMemory = key to scanned
                scanned
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
    }
    internal fun previewStarLoadedIds(): Set<Long> = hydrated.toSet()
    internal fun strokeCache(mode: StrokeCacheMode) {
        updateLibrary(mutableLibrary.value.value.copy(strokeCache = mode))
        onCanvasChange?.invoke()
    }
    internal fun undoRedoHistoryLimit(limit: Int) =
        updatePreferences(mutablePreferences.value.value.copy(undoRedoHistoryLimit = limit))
    internal fun theme(mode: jp.handwriting.note.storage.AppThemeMode) = updateLibrary(mutableLibrary.value.value.copy(theme = mode))
    internal fun amoled(enabled: Boolean) = updateLibrary(mutableLibrary.value.value.copy(amoled = enabled))
    internal suspend fun thumbnail(id: String): android.graphics.Bitmap? = withContext(Dispatchers.IO) {
        runCatching { repository?.previewBitmap(id) }.getOrNull()
    }
    internal fun createFolder(name: String, parent: String?) = updateLibrary(mutableLibrary.value.value.added(name.trim().ifEmpty { AppMessages.text(R.string.new_folder) }, parent))
    internal fun renameFolder(id: String, name: String) = updateLibrary(mutableLibrary.value.value.let { value ->
        value.copy(folders = value.folders.map { if (it.id == id) it.copy(name = NoteFiles.validTitle(name.trim().ifEmpty { AppMessages.text(R.string.new_folder) })) else it })
    })
    internal fun deleteFolder(id: String) { runCatching { updateLibrary(mutableLibrary.value.value.removedFolder(id)) }.onFailure { fail(it as Exception) } }
    internal fun sortFolders(parent: String?, sort: jp.handwriting.note.storage.FolderSort) = updateLibrary(mutableLibrary.value.value.let { it.copy(folderSorts = it.folderSorts + (parent.orEmpty() to sort)) })
    internal fun reorderFolders(parent: String?, ids: List<String>) = updateLibrary(mutableLibrary.value.value.reorderedFolders(parent, ids))
    internal fun moveFolder(id: String, newParent: String?) = updateLibrary(mutableLibrary.value.value.movedFolder(id, newParent))
    internal fun moveNote(id: String, folder: String?) = updateLibrary(mutableLibrary.value.value.moved(id, folder))
    internal fun sortNotes(folder: String?, sort: jp.handwriting.note.storage.NoteSort) = updateLibrary(mutableLibrary.value.value.let { it.copy(sorts = it.sorts + (folder.orEmpty() to sort)) })
    internal fun reorderNotes(folder: String?, ids: List<String>) = updateLibrary(mutableLibrary.value.value.reordered(folder, ids))
    internal fun folderColor(id: String, rgb: Int) = updateLibrary(mutableLibrary.value.value.let { value ->
        value.copy(folders = value.folders.map { if (it.id == id) it.copy(color = rgb or 0xFF000000.toInt()) else it })
    })
    internal fun retryLibrary() { librarySaves?.request(mutableLibrary.value.value) }
    private fun updateLibrary(value: LibraryPreferences) {
        notebookStorage?.settingsEdited()
        mutableLibrary.value = mutableLibrary.value.copy(value = value)
        librarySaves?.request(value)
    }
    internal val eraserRadius get() = mutablePreferences.value.value.eraserSize / 2f
    internal fun retryPreferences() { preferenceSaves?.request(mutablePreferences.value.value) }
    private fun applyPreferences(state: ToolPreferencesUi) {
        mutablePreferences.value = state
        edits.historyLimit = state.value.undoRedoHistoryLimit
    }
    private fun updatePreferences(value: ToolPreferences) {
        notebookStorage?.settingsEdited()
        applyPreferences(mutablePreferences.value.copy(value = value))
        preferenceSaves?.request(value)
    }
    internal fun chooseLassoMode(mode: LassoMode) {
        if (!mutableUi.value.busy) updatePreferences(mutablePreferences.value.value.copy(lassoMode = mode))
    }
    internal fun pinchResizeMedia(enabled: Boolean) = updatePreferences(mutablePreferences.value.value.copy(pinchResizeMedia = enabled))
    internal fun lassoIncludeMedia(enabled: Boolean) {
        if (!mutableUi.value.busy) updatePreferences(mutablePreferences.value.value.copy(lassoIncludeMedia = enabled))
    }
    internal fun isSelected(stroke: EditorStroke) = stroke.storageId in selectedStorageIds
    private fun refreshSelection() {
        canvasRevision++
        selectedStorageIds = selection.values.map { it.storageId }.toSet()
        val bounds = selection.values.mapNotNull { it.bounds }
        selectionBounds = if (bounds.isEmpty()) null else StrokeIndex.Bounds(
            bounds.minOf { it.xMin }, bounds.minOf { it.yMin }, bounds.maxOf { it.xMax }, bounds.maxOf { it.yMax })
    }
    internal fun clearSelection() {
        selection.clear(); selectionOffset = WorldPoint(0f, 0f); selectionScale = 1f; refreshSelection()
        mutableUi.value = mutableUi.value.copy(selectionCount = 0)
        updateSelectionOverlay()
        onCanvasChange?.invoke()
    }
    internal val hasSelection get() = selection.isNotEmpty()
    internal fun hitsSelection(x: Float, y: Float, extraPadding: Float = 0f): Boolean =
        SelectionHitTest.contains(selectionBounds, selectionOffset, x, y, viewport.scale, extraPadding)
    /** Resolve before routing DOWN, so an outside contact also starts drawing or panning. */
    internal fun beginCanvasContact(x: Float, y: Float): Boolean {
        if (SelectionHitTest.contains(selectionBounds, selectionOffset, x, y, viewport.scale)) return true
        if (selectionBounds != null) {
            penButton.dismissLasso()
            clearSelection()
            publish()
        }
        return false
    }
    internal fun beginSelectionGesture() { selectionGesture = true; publish() }
    internal fun selectImportedImage(x: Float, y: Float): Boolean {
        if (mutableUi.value.busy || selectionWorking || insertingSpace) return false
        val hit = index.query(StrokeIndex.Bounds(x, y, x, y)).lastOrNull { (_, stroke) ->
            stroke.image?.let { x in it.left..(it.left + it.width) && y in it.top..(it.top + it.height) } == true
        } ?: return false
        clearSelection()
        selection[hit.first] = hit.second
        refreshSelection(); publish()
        return true
    }
    internal fun previewImageResize(factor: Float) {
        val image = resizableImage ?: return
        if (!factor.isFinite() || selectionWorking) return
        val maximum = ((Viewport.WIDTH - image.left - selectionOffset.x) / image.width).coerceAtLeast(0.01f)
        val minimum = minOf(maximum, 24f / minOf(image.width, image.height))
        selectionScale = factor.coerceIn(minimum, maximum)
        updateSelectionOverlay(); onCanvasChange?.invoke()
    }
    internal fun previewImagePinch(factor: Float, center: WorldPoint) {
        val image = resizableImage ?: return
        if (!factor.isFinite() || !center.x.isFinite() || !center.y.isFinite() || selectionWorking) return
        // Clamp the size at the page edges without shifting the gesture's fixed image center.
        val maximum = minOf(2f * center.x / image.width, 2f * (Viewport.WIDTH - center.x) / image.width,
            2f * center.y / image.height).coerceAtLeast(0.01f)
        val minimum = minOf(maximum, 24f / minOf(image.width, image.height))
        selectionScale = factor.coerceIn(minimum, maximum)
        val resized = image.resizedFromCenter(selectionScale, center.x, center.y)
        selectionOffset = WorldPoint(resized.left - image.left, resized.top - image.top)
        updateSelectionOverlay(); onCanvasChange?.invoke()
    }
    internal fun selectLasso(points: List<WorldPoint>, visibleTargets: Set<EditorStroke>? = null) {
        if (edits.busy || selectionWorking) return
        selectionGesture = false
        val polygon = LassoGeometry(points)
        if (!polygon.valid) { clearSelection(); publish(); return }
        val candidates = index.query(StrokeIndex.Bounds(points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x }, points.maxOf { it.y }))
        val includeMedia = mutablePreferences.value.value.lassoIncludeMedia
        selectionWorking = true; publish()
        viewModelScope.launch {
            try {
                val selected = withContext(Dispatchers.Default) { candidates.filter { (_, stroke) ->
                    if (visibleTargets != null && stroke !in visibleTargets) return@filter false
                    stroke.image?.let { image ->
                        if (!includeMedia) return@filter false
                        val corners = listOf(WorldPoint(image.left, image.top), WorldPoint(image.left + image.width, image.top),
                            WorldPoint(image.left + image.width, image.top + image.height), WorldPoint(image.left, image.top + image.height))
                        return@filter corners.all(polygon::contains)
                    }
                    val input = stroke.ink.inputs
                    var previous: WorldPoint? = null
                    (0 until input.size).any { i ->
                        val p = input[i]; val current = WorldPoint(p.x, p.y)
                        val hit = previous?.let { polygon.intersects(it, current) } ?: polygon.contains(current)
                        previous = current; hit
                    }
                } }
                selection.clear(); selected.forEach { (id, value) -> selection[id] = value }; refreshSelection()
            } catch (e: Exception) { fail(e) }
            finally { selectionWorking = false; publish() }
        }
    }
    internal fun previewSelectionMove(dx: Float, dy: Float) {
        if (!dx.isFinite() || !dy.isFinite() || selectionWorking) return
        if (insertingSpace) {
            selectionOffset = WorldPoint(0f, dy.coerceAtLeast(0f))
            updateSelectionOverlay()
            onCanvasChange?.invoke()
            return
        }
        val b = selectionBounds ?: return
        // Keep an edge-crossing legacy stroke where it is on a tap; a drag cannot
        // push it farther outside the writable area.
        selectionOffset = WorldPoint(dx.coerceIn(minOf(0f, -b.left), maxOf(0f, Viewport.WIDTH - b.right)), dy.coerceAtLeast(minOf(0f, -b.top)))
        updateSelectionOverlay()
        onCanvasChange?.invoke()
    }
    internal fun cancelSelectionMove() { selectionOffset = WorldPoint(0f, 0f); selectionScale = 1f; selectionGesture = false; publish() }
    internal fun beginSpaceInsertion(y: Float, hasUnloadedBelow: Boolean = false): Boolean {
        if (mutableUi.value.busy || !y.isFinite()) return false
        clearSelection()
        // A stroke crossing the insertion line moves as a whole; never cut handwriting.
        edits.snapshot().filter { (it.value.bounds?.yMax ?: Float.NEGATIVE_INFINITY) >= y }
            .forEach { selection[it.id] = it.value }
        refreshSelection()
        if (selection.isEmpty() && !hasUnloadedBelow) { publish(); return false }
        insertingSpace = true
        spaceInsertionY = y
        beginSelectionGesture()
        return true
    }
    internal fun cancelPendingSpaceInsertion() {
        val hadPending = spacePrepareJob?.isActive == true
        spacePrepareJob?.cancel(); spacePrepareJob = null
        if (hadPending && !closing && !insertingSpace && !hydratingAll && lazyBase != null && regionJob?.isActive != true) {
            startBackgroundLoading()
        }
    }
    internal fun cancelSpaceInsertion() {
        spacePrepareJob?.cancel(); spacePrepareJob = null
        spacePrefetchJob?.cancel(); spacePrefetchJob = null
        insertingSpace = false
        spaceInsertionY = null
        selectionGesture = false
        clearSelection()
        publish()
        if (!closing && lazyBase != null && !hydratingAll && regionJob?.isActive != true) startBackgroundLoading()
    }
    internal fun commitSelectionMove(clearAfter: Boolean = false, onFinished: (() -> Unit)? = null) {
        val delta = selectionOffset
        val factor = selectionScale
        if (edits.busy || selectionWorking) return
        selectionGesture = false
        val spaceY = spaceInsertionY.takeIf { insertingSpace }
        if ((selection.isEmpty() && spaceY == null) || (delta == WorldPoint(0f, 0f) && factor == 1f)) {
            if (clearAfter) cancelSpaceInsertion() else cancelSelectionMove()
            onFinished?.invoke()
            return
        }
        val before = selection.toMap()
        val prefetch = if (spaceY != null) spacePrefetchJob else null
        spacePrefetchJob = null
        val noteId = mutableWorkspace.value.current?.id
        selectionWorking = true; publish()
        viewModelScope.launch {
            try {
                val unloadedBelow = if (spaceY != null && noteId != null) {
                    val base = lazyBase?.takeIf { it.info.id == noteId }
                    when {
                        prefetch != null -> prefetch.await()
                        base != null -> {
                            val loaded = hydrated.toSet()
                            withContext(Dispatchers.IO) {
                                repository!!.loadRegion(base.info.id, spaceY, Float.POSITIVE_INFINITY, loaded)
                            }
                        }
                        else -> emptyList()
                    }
                } else emptyList()
                if (noteId != null && (mutableWorkspace.value.current?.id != noteId || closing)) return@launch
                val extraToMove = if (unloadedBelow.isNotEmpty() && spaceY != null) {
                    val added = unloadedBelow.filter { it.id !in hydrated }
                    if (added.isNotEmpty()) {
                        hydrated.addAll(added.map { it.id })
                        hydrateRead(added)
                        lazyBase?.let { base -> if (base.strokes.size == hydrated.size) lazyBase = null }
                    }
                    added.filter { (it.value.bounds?.yMax ?: Float.NEGATIVE_INFINITY) >= spaceY }
                        .associate { it.id to it.value }
                } else emptyMap()
                val targets = if (extraToMove.isEmpty()) before else before + extraToMove
                if (targets.isNotEmpty()) {
                    val moved = withContext(Dispatchers.Default) { targets.mapValues { (_, stroke) ->
                        if (factor != 1f && stroke.image != null) EditorStroke(stroke.image.resized(factor).translated(delta.x, delta.y))
                        else stroke.translated(delta.x, delta.y)
                    } }
                    selectionOffset = WorldPoint(0f, 0f); selectionScale = 1f
                    edits.replace(moved)
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { fail(e) }
            finally {
                selectionOffset = WorldPoint(0f, 0f); selectionScale = 1f; selectionWorking = false
                if (clearAfter) { insertingSpace = false; spaceInsertionY = null; clearSelection() }
                publish()
                if (clearAfter && !closing && lazyBase != null && !hydratingAll && regionJob?.isActive != true) {
                    startBackgroundLoading()
                }
                onFinished?.invoke()
            }
        }
    }
    internal fun deleteSelection() {
        if (mutableUi.value.busy) return
        edits.delete(selection.keys.toSet()); clearSelection()
    }
    internal fun selectedStrokes(): List<EditorStroke> {
        check(!mutableUi.value.busy) { AppMessages.text(R.string.wait_stroke_action) }
        return selection.toSortedMap().values.toList()
    }
    internal fun copySelection(onCopied: () -> Unit = {}) {
        val clipboard = strokeClipboard ?: return
        val noteId = mutableWorkspace.value.current?.id ?: return
        if (mutableWorkspace.value.working || mutableUi.value.busy || selection.isEmpty()) return
        val strokes = selectedStrokes()
        selectionWorking = true
        publish()
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { clipboard.write(strokes) }
                mutableClipboardAvailable.value = true
                if (mutableWorkspace.value.current?.id != noteId) return@launch
                clearSelection()
                onCopied()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { fail(e) }
            finally {
                selectionWorking = false
                publish()
            }
        }
    }
    internal fun cutSelection() {
        val clipboard = strokeClipboard ?: return
        val noteId = mutableWorkspace.value.current?.id ?: return
        if (mutableWorkspace.value.working || mutableUi.value.busy || selection.isEmpty()) return
        val ids = selection.keys.toSet()
        val strokes = selectedStrokes()
        selectionWorking = true
        publish()
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { clipboard.write(strokes) }
                mutableClipboardAvailable.value = true
                if (mutableWorkspace.value.current?.id != noteId) return@launch
                edits.delete(ids)
                clearSelection()
                enqueueSave(force = true)?.let { generation ->
                    // A failed save remains queued for the existing retry action.
                    if (saves?.flush(generation) == false) return@launch
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { fail(e) }
            finally {
                selectionWorking = false
                publish()
            }
        }
    }
    internal fun pasteAtViewportCenter() {
        pasteAt(
            worldX = (viewport.position.left + viewport.right) / 2f,
            worldY = (viewport.position.top + viewport.bottom) / 2f,
        )
    }
    internal fun pasteAt(worldX: Float, worldY: Float) {
        val clipboard = strokeClipboard ?: return
        val noteId = mutableWorkspace.value.current?.id ?: return
        if (!clipboardAvailable.value || mutableWorkspace.value.working || mutableUi.value.busy) return
        selectionWorking = true
        publish()
        viewModelScope.launch {
            try {
                val strokes = withContext(Dispatchers.IO) {
                    try {
                        clipboard.read()
                    } catch (e: Exception) {
                        throw IllegalStateException(AppMessages.text(R.string.stroke_clipboard_invalid), e)
                    }
                }
                if (mutableWorkspace.value.current?.id != noteId) return@launch
                val pasted = withContext(Dispatchers.Default) {
                    val bounds = NoteExport.selectionBounds(strokes)
                    val left = (worldX - bounds.width() / 2f).coerceIn(0f, maxOf(0f, Viewport.WIDTH - bounds.width()))
                    val top = (worldY - bounds.height() / 2f).coerceAtLeast(0f)
                    strokes.map { it.translated(left - bounds.left, top - bounds.top) }
                }
                if (mutableWorkspace.value.current?.id == noteId) selectAddedStrokes(pasted)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { fail(e) }
            finally {
                selectionWorking = false
                publish()
            }
        }
    }
    internal suspend fun exportNotebookFile(id: String, target: File) {
        if (mutableWorkspace.value.current?.id == id) {
            check(!mutableUi.value.busy && !closing) { AppMessages.text(R.string.wait_stroke_export) }
            val generation = enqueueSave(force = true)
            check(generation == null || saves!!.flush(generation)) { AppMessages.text(R.string.wait_note) }
        }
        withContext(Dispatchers.IO) {
            val context = currentCoroutineContext()
            checkNotNull(repository).exportNotebook(id, target) { context.ensureActive() }
        }
    }
    internal suspend fun exportSnapshot(id: String): NoteSnapshot {
        val info = mutableWorkspace.value.current
        if (info?.id == id) {
            check(!mutableUi.value.busy && !closing) { AppMessages.text(R.string.wait_stroke_export) }
            hydrateAll()
            val entries = edits.snapshot()
            return NoteSnapshot(NoteManifest(info, entries.map { StrokeRef(it.id, it.value.storageId) }, edits.nextEntryId), entries)
        }
        return withContext(Dispatchers.IO) { checkNotNull(repository).loadForExport(id).let { NoteSnapshot(it.manifest, it.entries) } }
    }
    internal fun duplicateSelection() {
        if (mutableUi.value.busy || mutableWorkspace.value.current == null || selection.isEmpty()) return
        val strokes = selectedStrokes()
        val bounds = NoteExport.selectionBounds(strokes)
        val shift = 20f / viewport.scale
        val left = (bounds.left + shift).coerceIn(0f, maxOf(0f, Viewport.WIDTH - bounds.width()))
        val top = (bounds.top + shift).coerceAtLeast(0f)
        val pasted = strokes.map { it.translated(left - bounds.left, top - bounds.top) }
        selectAddedStrokes(pasted)
    }
    private fun selectAddedStrokes(strokes: List<EditorStroke>) {
        val ids = edits.addAll(strokes)
        selection.clear(); ids.zip(strokes).forEach { (id, stroke) -> selection[id] = stroke }
        refreshSelection(); publish()
    }
    internal fun resolveCompletedStroke(
        operation: Long,
        stroke: Stroke,
        onUnderlineMarked: ((EditorStroke) -> Unit)? = null,
    ): EditorStroke {
        val source = EditorStroke(stroke)
        val strokeTool = if (stroke.brush.family == InkBrushes.highlighter) EditorTool.HIGHLIGHTER else EditorTool.PEN
        val underlineBounds = source.bounds?.let { StrokeIndex.Bounds(it.xMin, it.yMin, it.xMax, it.yMax) }
        if (!mutablePreferences.value.value.underlineMarkFor(strokeTool) ||
            underlineBounds == null ||
            !UnderlineMarkRecognition.isCandidateLine(underlineBounds)
        ) {
            edits.resolveStroke(operation, source)
            return source
        }
        edits.resolveStroke(operation, source) { line ->
            val existingInk = index.query(UnderlineMarkRecognition.searchRegion(underlineBounds)).mapNotNull { (_, existing) ->
                if (existing.inkOrNull == null) null
                else existing.bounds?.let { StrokeIndex.Bounds(it.xMin, it.yMin, it.xMax, it.yMax) }
            }
            if (UnderlineMarkRecognition.matches(underlineBounds, existingInk)) {
                line.withUnderlineMark().also { onUnderlineMarked?.invoke(it) }
            } else line
        }
        return source
    }
    internal fun updateSelectionOverlay() {
        val bounds = selectionBounds
        if (bounds == null || insertingSpace) { mutableSelectionOverlay.value = null; return }
        val left = viewport.screenX(bounds.left + selectionOffset.x)
        val top = viewport.screenY(bounds.top + selectionOffset.y)
        val right = viewport.screenX(bounds.left + (bounds.right - bounds.left) * selectionScale + selectionOffset.x)
        val bottom = viewport.screenY(bounds.top + (bounds.bottom - bounds.top) * selectionScale + selectionOffset.y)
        mutableSelectionOverlay.value = if (right < 0 || bottom < 0 || left > viewport.width || top > viewport.height) null
            else SelectionOverlay(left, top, right, bottom, !mutableUi.value.busy, selection.values.none { it.image != null })
    }
    internal fun updateViewportOverlay() {
        mutableZoomPercent.value = viewport.zoomPercent
        mutableVisibleRegion.value = StrokeIndex.Bounds(viewport.position.left, viewport.position.top, viewport.right, viewport.bottom)
        updateSelectionOverlay()
        requestVisibleRegion()
    }
    private fun hydrateRead(entries: List<OrderedEdits.Entry<EditorStroke>>) {
        applyingRead = true
        try { edits.hydrate(entries) } finally { applyingRead = false }
    }
    private fun requestVisibleRegion() {
        val base = lazyBase ?: return
        // Load the final viewport rather than cancel/restart IO for every sample.
        if (restoring || closing || hydratingAll || viewportGestureActive) return
        val top = viewport.position.top
        val bottom = viewport.bottom
        if (regionTop == top && regionBottom == bottom) return
        regionTop = top; regionBottom = bottom
        stopBackgroundLoading()
        val run = ++regionRun
        regionJob?.cancel()
        // A viewport change usually stays in already loaded content. Checking the
        // repository must not disable tools/input while waiting for its IO lock.
        regionLoading = false; regionFailed = false
        publish()
        regionJob = viewModelScope.launch {
            try {
                do {
                    val requestedTop = regionTop; val requestedBottom = regionBottom
                    val loaded = hydrated.toSet()
                    val needed = withContext(Dispatchers.IO) { repository!!.regionPending(base.info.id, requestedTop, requestedBottom, loaded) }
                    if (needed) {
                        if (lazyBase !== base || closing) return@launch
                        regionLoading = true; publish()
                        val entries = withContext(Dispatchers.IO) {
                            repository!!.loadRegion(base.info.id, requestedTop, requestedBottom, loaded)
                        }
                        for (batch in entries.chunked(32)) {
                            // Reading never locks the editor. Defer only publishing
                            // incoming content so an active contact keeps its targets.
                            while (edits.busy || viewportGestureActive || selectionWorking || selectionGesture || insertingSpace)
                                kotlinx.coroutines.delay(16)
                            if (lazyBase !== base || closing) return@launch
                            val added = batch.filter { it.id !in hydrated }
                            hydrated.addAll(added.map { it.id }); hydrateRead(added)
                            if (base.strokes.size == hydrated.size) lazyBase = null
                            kotlinx.coroutines.yield()
                        }
                    }
                } while (requestedTop != regionTop || requestedBottom != regionBottom)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { regionFailed = true; fail(e) }
            finally { if (regionRun == run && (lazyBase === base || mutableWorkspace.value.current?.id == base.info.id)) {
                regionLoading = false; publish()
                if (regionFailed) { regionTop = Float.NaN; regionBottom = Float.NaN }
                else if (!closing && lazyBase === base) startBackgroundLoading()
            } }
        }
    }
    private suspend fun hydrateAll() {
        val base = lazyBase ?: return
        hydratingAll = true
        stopBackgroundLoading()
        try {
            regionJob?.cancel(); regionJob?.join()
            regionLoading = true; publish()
            while (hydrated.size < base.strokes.size) {
                val loaded = hydrated.toSet()
                val entries = withContext(Dispatchers.IO) {
                    val context = currentCoroutineContext()
                    repository!!.loadNextRegion(base.info.id, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, loaded) { context.ensureActive() }
                }
                check(entries.isNotEmpty()) { "Referenced notebook content is missing" }
                for (batch in entries.chunked(128)) {
                    while (edits.busy || viewportGestureActive || selectionWorking || selectionGesture || insertingSpace)
                        kotlinx.coroutines.delay(16)
                    check(lazyBase === base && !closing) { AppMessages.text(R.string.wait_note) }
                    val added = batch.filter { it.id !in hydrated }
                    hydrated.addAll(added.map { it.id }); hydrateRead(added)
                    kotlinx.coroutines.yield()
                }
            }
            lazyBase = null
        } finally { hydratingAll = false; regionLoading = false; publish() }
    }
    private fun stopBackgroundLoading() {
        backgroundRun++
        backgroundLoadJob?.cancel(); backgroundLoadJob = null
        backgroundLoading = false
    }
    private fun startBackgroundLoading() {
        val base = lazyBase ?: return
        if (closing || hydratingAll || backgroundLoadJob?.isActive == true) return
        stopBackgroundLoading()
        val run = backgroundRun
        backgroundLoading = true
        backgroundLoadJob = viewModelScope.launch {
            try {
                val context = currentCoroutineContext()
                fun active() = backgroundRun == run && lazyBase === base && !closing
                fun interacting() = viewportGestureActive || edits.busy || selectionWorking || selectionGesture || insertingSpace ||
                    regionJob?.isActive == true || hydratingAll
                while (active()) {
                    awaitPrefetchIdle(::interacting)
                    if (!active()) break
                    val loaded = hydrated.toSet()
                    val height = (viewport.bottom - viewport.position.top).coerceAtLeast(1000f)
                    val top = (viewport.position.top - height).coerceAtLeast(0f)
                    val bottom = viewport.bottom + height
                    val entries = try {
                        withContext(Dispatchers.IO) {
                            repository!!.loadNextRegion(base.info.id, top, bottom, loaded) {
                                context.ensureActive()
                                if (!prefetchIdle.isIdle()) throw PrefetchInterrupted()
                            }
                        }
                    } catch (_: PrefetchInterrupted) { continue }
                    if (!active()) break
                    if (entries.isEmpty()) break // Unread distant regions remain referenced, never assumed empty.
                    for (batch in entries.chunked(128)) {
                        awaitPrefetchIdle(::interacting)
                        if (!active()) return@launch
                        val added = batch.filter { it.id !in hydrated }
                        hydrated.addAll(added.map { it.id }); hydrateRead(added)
                        if (base.strokes.size == hydrated.size) lazyBase = null
                        kotlinx.coroutines.delay(16)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { if (backgroundRun == run && lazyBase === base) fail(e) }
            finally { if (backgroundRun == run) { backgroundLoading = false; publish() } }
        }
        publish()
    }
    private class PrefetchInterrupted : kotlinx.coroutines.CancellationException()

    private suspend fun awaitPrefetchIdle(interacting: () -> Boolean) {
        do {
            prefetchIdle.awaitIdle()
            while (interacting()) kotlinx.coroutines.delay(20)
        } while (!prefetchIdle.isIdle())
    }
    private suspend fun hydrateRange(base: NoteManifest, top: Float, bottom: Float) {
        stopBackgroundLoading()
        regionJob?.cancel(); regionJob?.join()
        regionLoading = true; publish()
        try {
            val loaded = hydrated.toSet()
            val entries = withContext(Dispatchers.IO) {
                repository!!.loadRegion(base.info.id, top, bottom, loaded)
            }
            if (lazyBase !== base || closing) return
            val added = entries.filter { it.id !in hydrated }
            if (added.isNotEmpty()) {
                hydrated.addAll(added.map { it.id })
                hydrateRead(added)
                if (base.strokes.size == hydrated.size) lazyBase = null
            }
            if (top == viewport.position.top && bottom == viewport.bottom) {
                regionTop = top; regionBottom = bottom
            }
        } finally {
            regionLoading = false; publish()
        }
    }
    private fun startSpacePrefetch(noteId: String, y: Float) {
        val base = lazyBase?.takeIf { it.info.id == noteId } ?: return
        val loaded = hydrated.toSet()
        spacePrefetchJob?.cancel()
        spacePrefetchJob = viewModelScope.async(Dispatchers.IO) {
            repository!!.loadRegion(base.info.id, y, Float.POSITIVE_INFINITY, loaded)
        }
    }
    internal fun prepareSpaceInsertion(y: Float, ready: (Boolean) -> Unit) {
        if (!y.isFinite() || mutableUi.value.busy || closing) { ready(false); return }
        val noteId = mutableWorkspace.value.current?.id ?: run { ready(false); return }
        spacePrepareJob?.cancel()
        val initialBase = lazyBase?.takeIf { it.info.id == noteId }
        if (initialBase == null) {
            ready(beginSpaceInsertion(y))
            return
        }
        spacePrepareJob = viewModelScope.launch {
            try {
                val top = viewport.position.top
                val bottom = viewport.bottom
                val viewportKnownLoaded = regionTop == top && regionBottom == bottom &&
                    !regionLoading && !regionFailed && regionJob?.isActive != true
                if (!viewportKnownLoaded) {
                    val loaded = hydrated.toSet()
                    val visiblePending = withContext(Dispatchers.IO) {
                        repository!!.regionPending(initialBase.info.id, top, bottom, loaded)
                    }
                    if (mutableWorkspace.value.current?.id != noteId || closing) return@launch
                    if (visiblePending && lazyBase === initialBase) {
                        hydrateRange(initialBase, top, bottom)
                    }
                }
                if (mutableWorkspace.value.current?.id != noteId || closing) return@launch
                val hasLoadedBelow = edits.snapshot().any { (it.value.bounds?.yMax ?: Float.NEGATIVE_INFINITY) >= y }
                val currentBase = lazyBase?.takeIf { it.info.id == noteId }
                val hasUnloadedBelow = if (!hasLoadedBelow && currentBase != null) {
                    val loaded = hydrated.toSet()
                    withContext(Dispatchers.IO) {
                        repository!!.regionPending(currentBase.info.id, y, Float.POSITIVE_INFINITY, loaded)
                    }
                } else false
                if (mutableWorkspace.value.current?.id != noteId || closing) return@launch
                if (!hasLoadedBelow && !hasUnloadedBelow) {
                    ready(false)
                    return@launch
                }
                stopBackgroundLoading()
                regionJob?.cancel()
                val started = beginSpaceInsertion(y, hasUnloadedBelow = hasUnloadedBelow)
                if (started && lazyBase?.info?.id == noteId) {
                    startSpacePrefetch(noteId, y)
                }
                ready(started)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { fail(e); ready(false) }
        }
    }
    fun brushForPressure(supported: Boolean): Brush = if (supported) {
        pressureBrush ?: createBrush(mutableUi.value).also { pressureBrush = it }
    } else {
        fixedWidthBrush ?: createBrush(mutableUi.value, pressure = false).also { fixedWidthBrush = it }
    }
    fun buttonChanged() = publish()
    internal fun buttonAction(button: PenButton, action: PenButtonAction) {
        resetButton()
        updatePreferences(mutablePreferences.value.value.let { it.copy(buttonActions = it.buttonActions.mapIndexed { index, old -> if (index == button.ordinal) action else old }) })
    }
    fun handlePenButton(device: Int, name: String?, key: Int, down: Boolean, repeat: Int): Boolean =
        penButton.handle(device, name, key, down, repeat, mutablePreferences.value.value.buttonActions) { action ->
            if (mutableWorkspace.value.current != null) when (action) {
                PenButtonAction.PEN -> chooseTool(EditorTool.PEN)
                PenButtonAction.HIGHLIGHTER -> chooseTool(EditorTool.HIGHLIGHTER)
                PenButtonAction.ERASER -> chooseTool(EditorTool.ERASER)
                PenButtonAction.LASSO -> chooseTool(EditorTool.LASSO)
                PenButtonAction.UNDO -> if (!mutableUi.value.busy) edits.undo()
                PenButtonAction.REDO -> if (!mutableUi.value.busy) edits.redo()
                PenButtonAction.FIT_WIDTH -> if (!mutableUi.value.busy) fitWidth()
                else -> Unit
            }
        }
    fun resetButton() { penButton.reset(); publish() }
    internal val isEraserActive get() = penButton.held || mutableUi.value.tool == EditorTool.ERASER
    fun effectiveTool() = when {
        selectionBounds != null -> EditorTool.LASSO
        penButton.held -> EditorTool.ERASER
        penButton.lassoHeld -> EditorTool.LASSO
        else -> mutableUi.value.tool
    }

    fun erase(id: Long, x0: Float, y0: Float, x1: Float, y1: Float, radius: Float, visibleTargets: Set<EditorStroke>? = null) {
        // Sweep between samples as well as through historical samples, avoiding gaps on fast moves.
        val padding = radius
        val left = min(x0, x1) - padding; val right = max(x0, x1) + padding
        val top = min(y0, y1) - padding; val bottom = max(y0, y1) + padding
        edits.erase(id, candidates = { index.query(StrokeIndex.Bounds(left, top, right, bottom)).map { it.first } }) {
            if (visibleTargets != null && it !in visibleTargets) return@erase false
            val bounds = it.bounds
            bounds != null && bounds.xMax >= left && bounds.xMin <= right &&
                bounds.yMax >= top && bounds.yMin <= bottom && it.image == null && CircularEraser.hits(it.ink.shape, x0, y0, x1, y1, radius)
        }
    }

    private fun publish() {
        mutableUi.value = mutableUi.value.copy(
            temporaryEraser = penButton.held,
            temporaryLasso = penButton.lassoHeld,
            strokes = edits.entries.size + (lazyBase?.strokes?.size?.minus(hydrated.size) ?: 0),
            contentRevision = canvasRevision,
            loadingRegion = regionLoading,
            loadingRest = backgroundLoading,
            partialContent = lazyBase != null,
            // IO progress/errors are separate from document operations. A slow or
            // failed read must never disable navigation, tools or new handwriting.
            busy = edits.busy || selectionWorking || selectionGesture,
            canUndo = edits.canUndo && !selectionWorking && !selectionGesture,
            canRedo = edits.canRedo && !selectionWorking && !selectionGesture,
            selectionCount = selection.size,
        )
        updateViewportOverlay()
        onCanvasChange?.invoke()
        enqueueSave()
    }
    private fun refreshBrushes() {
        pressureBrush = createBrush(mutableUi.value)
        fixedWidthBrush = createBrush(mutableUi.value, pressure = false)
    }
    private fun createBrush(ui: EditorUi, pressure: Boolean = true) = Brush.createWithColorIntArgb(
        if (ui.tool == EditorTool.HIGHLIGHTER) InkBrushes.highlighter
        else if (pressure && ui.tool == EditorTool.PEN) InkBrushes.pressurePen(mutablePreferences.value.value.pressureCurve)
        else StockBrushes.marker(StockBrushes.MarkerVersion.V1), ui.color, PenStyle.brushWidth(ui.size),
        StrokeFidelity.displayEpsilon(PenStyle.brushWidth(ui.size)),
    )
}
