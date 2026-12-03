package jp.handwriting.note.storage

/** A fixed Format 3 revision used while a viewport is loaded in batches. */
internal class SpatialNoteSource(private val store: ImmutableNoteStore, private val root: ImmutableNoteStore.Root,
    val recovered: Boolean = false) {
    val manifest = store.manifest(root)
    val revisionId get() = root.id
    // The page objects bind stroke IDs, placements and body hashes. Titles and thumbnails
    // can change without changing any of those objects.
    val strokeContentId by lazy {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        root.pages.forEach { digest.update(it.objectId.toByteArray(Charsets.US_ASCII)) }
        ContentHash.hex(digest.digest())
    }
    val bottom get() = root.bottom
    fun pending(top: Float, bottom: Float, loaded: Set<Long>) = store.pending(root, top, bottom, loaded)
    fun records(top: Float, bottom: Float, loaded: Set<Long>, checkpoint: () -> Unit = {}) =
        store.verifiedVisible(root, top, bottom, loaded, checkpoint)
    fun allRecords(checkpoint: () -> Unit) = store.verifiedRead(root, manifest.strokes.sortedBy { it.id }, checkpoint)
    fun <T> load(top: Float, bottom: Float, loaded: Set<Long>, checkpoint: () -> Unit = {}, decode: (StrokeRef, ByteArray) -> T): List<T> =
        records(top, bottom, loaded, checkpoint).map { decode(it.ref, it.bytes) }
    fun nextRecords(top: Float, bottom: Float, loaded: Set<Long>, checkpoint: () -> Unit = {}) =
        store.verifiedVisible(root, top, bottom, loaded, checkpoint, onePage = true)
}
