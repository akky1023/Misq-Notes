package jp.handwriting.note.storage

/** A fixed Format 3 revision used while a viewport is loaded in batches. */
internal class SpatialNoteSource(private val store: ImmutableNoteStore, private val root: ImmutableNoteStore.Root,
    val recovered: Boolean = false) {
    val manifest = store.manifest(root)
    val revisionId get() = root.id
    val bottom get() = root.bottom
    fun pending(top: Float, bottom: Float, loaded: Set<Long>) = store.pending(root, top, bottom, loaded)
    fun records(top: Float, bottom: Float, loaded: Set<Long>, checkpoint: () -> Unit = {}) =
        store.verifiedVisible(root, top, bottom, loaded, checkpoint)
    fun plan(top: Float, bottom: Float, loaded: Set<Long>, checkpoint: () -> Unit): ImmutableNoteStore.VisibleRead =
        store.planVisible(root, top, bottom, loaded, checkpoint)
    fun allRecords(checkpoint: () -> Unit) = store.verifiedRead(root, manifest.strokes.sortedBy { it.id }, checkpoint)
    fun planAll(checkpoint: () -> Unit) = store.planAll(root, checkpoint)
    fun <T> load(top: Float, bottom: Float, loaded: Set<Long>, checkpoint: () -> Unit = {}, decode: (StrokeRef, ByteArray) -> T): List<T> =
        records(top, bottom, loaded, checkpoint).map { decode(it.ref, it.bytes) }
    fun nextRecords(top: Float, bottom: Float, loaded: Set<Long>, checkpoint: () -> Unit = {}) =
        store.verifiedVisible(root, top, bottom, loaded, checkpoint, onePage = true)
}
