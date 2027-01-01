package app.daiyu.android

import android.content.SharedPreferences
import android.net.Uri
import android.os.CancellationSignal
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.AttachmentKind
import app.daiyu.android.diagnostics.RuntimeDiagnostics.AttachmentPhase
import app.daiyu.android.media.video.*
import java.util.Collections
import java.util.UUID
import kotlinx.coroutines.*

/** Immutable handoff, NOT an acceptance or a network send. Originals remain owned by this draft. */
internal class VideoDraftRequest internal constructor(
    val conversation: String?,
    val owner: VideoAttachmentOwner,
    val revision: Long,
    val text: String,
    videos: List<VideoAttachment>,
    val images: MixedVideoImages? = null,
) {
    val videos: List<VideoAttachment> = immutableVideos(videos)
}

/** Only the parent's authoritative DB outcome may be used to settle a handoff (or recover UNKNOWN). */
internal enum class VideoDraftOutcome { ACCEPTED, REJECTED, UNKNOWN }

internal class VideoDraftReceipt(
    val conversation: String?,
    val owner: VideoAttachmentOwner,
    val revision: Long,
    videos: List<VideoAttachment>,
    val outcome: VideoDraftOutcome,
    val acceptedConversation: String? = null,
) {
    val videos: List<VideoAttachment> = immutableVideos(videos)
}

internal fun videoReceiptMatches(request: VideoDraftRequest, receipt: VideoDraftReceipt): Boolean =
    request.conversation == receipt.conversation && request.owner == receipt.owner &&
        request.revision == receipt.revision && request.videos == receipt.videos &&
        (receipt.outcome != VideoDraftOutcome.ACCEPTED || receipt.acceptedConversation == request.owner.conversationId)

/** Synchronous worker API; the host NEVER holds a lock across these calls. */
internal interface VideoDraftMedia {
    fun import(owner: VideoAttachmentOwner, uri: Uri, cancellation: CancellationSignal): VideoAttachment
    fun preview(video: VideoAttachment, maxEdge: Int, cancellation: CancellationSignal): VideoPreview
    fun openOriginal(video: VideoAttachment, cancellation: CancellationSignal): java.io.InputStream
    /** Enumerate only this exact draft owner; never message assets or other owners. */
    fun list(owner: VideoAttachmentOwner): List<VideoAttachment>
    /** Idempotent: absence is success; partial deletion or IO failure must throw. */
    fun remove(video: VideoAttachment)
}

private class AndroidDraftVideoMedia(private val media: AndroidVideoAttachments) : VideoDraftMedia {
    override fun import(owner: VideoAttachmentOwner, uri: Uri, cancellation: CancellationSignal) =
        media.import(owner, uri, cancellation)
    override fun preview(video: VideoAttachment, maxEdge: Int, cancellation: CancellationSignal) =
        media.preview(video.owner, video, maxEdge, cancellation)
    override fun openOriginal(video: VideoAttachment, cancellation: CancellationSignal) =
        media.store.openOriginal(video.owner, video) { cancellation.isCanceled }
    override fun list(owner: VideoAttachmentOwner) = media.store.list(owner)
    override fun remove(video: VideoAttachment) { media.store.remove(video.owner, video) }
}

/**
 * Main-thread confined durable draft host, independent of Controller/network/DB.
 * Retain this instance across Activity recreation and attach/detach callbacks, or restore a new
 * instance only after the old one can no longer execute journal writes (e.g. process death).
 * There must be one live writer per journal. Detached handoffs may still settle.
 * Only private imported VideoAttachment references are journalled. No persistable URI permission
 * is requested. Cancellation/visit invalidation is synchronous; provider work runs only on IO.
 */
internal class VideoChatHost internal constructor(
    private val persistence: VideoDraftPersistence,
    private val media: VideoDraftMedia,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val hostDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val acceptMixedImages: (String?, String) -> Boolean = { _, _ -> false },
) {
    constructor(preferences: SharedPreferences, media: AndroidVideoAttachments,
        acceptMixedImages: (String?, String) -> Boolean = { _, _ -> false }) :
        this(VideoHostDraftStore(preferences), AndroidDraftVideoMedia(media), acceptMixedImages = acceptMixedImages)

    sealed interface Item {
        val key: String
        data class Importing(override val key: String) : Item
        data class Ready(override val key: String, val video: VideoAttachment) : Item
        data class Failed(override val key: String, val failure: VideoAttachmentFailure) : Item
    }

    data class Snapshot internal constructor(
        val conversation: String?,
        val owner: VideoAttachmentOwner,
        val revision: Long,
        val visit: Long,
        val items: List<Item>,
        val fenced: Boolean,
        val storageFailed: Boolean,
        val visible: Boolean,
        val recovering: Boolean = false,
        val submitting: Boolean = false,
    ) {
        val remaining: Int get() = VideoHostDraftStore.MAX_VIDEOS - items.size
        val canSubmit: Boolean get() = visible && !fenced && !storageFailed && !recovering &&
            items.isNotEmpty() && items.all { it is Item.Ready }
    }

    /** Keep this exact ticket in the Activity-result callback; never substitute the latest ticket. */
    class Selection internal constructor(
        internal val identity: Any,
        val owner: VideoAttachmentOwner,
        val revision: Long,
        val visit: Long,
        val remaining: Int,
    )

    private class Session(val slot: String?, val owner: VideoAttachmentOwner, var revision: Long,
        var fenced: Boolean, val items: MutableList<Item>,
        val pendingDeletes: MutableList<VideoAttachment> = mutableListOf(), var mixedImageKey: String? = null) {
        val imports = mutableMapOf<String, CancellationSignal>()
        var submitting = false
    }

    private val thread = Thread.currentThread()
    // This scope intentionally outlives detach: late imports must delete only their own new assets.
    private val io = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val sessions = linkedMapOf<String?, Session>()
    // Opening a conversation is not a video reservation. Only owners with possible
    // private files or durable state belong in the bounded recovery journal.
    private val reservedOwners = mutableSetOf<VideoAttachmentOwner>()
    private var compactPending = false
    private val previews = mutableSetOf<CancellationSignal>()
    private val draftCovers = app.daiyu.android.ui.media.DraftThumbnailCache<VideoAttachment>(VideoHostDraftStore.MAX_VIDEOS)

    fun rememberDraftCover(expected: Snapshot, video: VideoAttachment, cover: ImageBitmap) {
        checkThread()
        if (current(expected) && video in videos(selected) && cover.width in 1..256 && cover.height in 1..256)
            draftCovers.put(video, cover)
    }

    internal fun borrowDraftCover(video: VideoAttachment, cover: ImageBitmap): app.daiyu.android.memory.DmrLease? {
        checkThread()
        return draftCovers.borrow(video, cover)
    }

    fun cachedDraftCover(video: VideoAttachment): ImageBitmap? {
        checkThread()
        return draftCovers.get(video)
    }

    fun draftCoversFor(request: VideoDraftRequest): Map<VideoAttachment, ImageBitmap> {
        checkThread()
        if (!visible || selected.slot != request.conversation || selected.owner != request.owner ||
            selected.revision != request.revision || videos(selected) != request.videos) return emptyMap()
        return request.videos.mapNotNull { video -> draftCovers.get(video)?.let { video to it } }.toMap()
    }
    private var changed: () -> Unit = {}
    private var storageFailed = false
    private var visible = false
    private var visit = 0L
    private var picker: Selection? = null
    private var excursion: Selection? = null
    private var excursionStopped = false
    private var returnedSelection: Pair<Selection, List<Uri>>? = null
    private var lifecycleBinding: DefaultLifecycleObserver? = null
    private val recoveringOwners = mutableSetOf<VideoAttachmentOwner>()
    private val deletingOwners = mutableSetOf<VideoAttachmentOwner>()
    private val reconcilingOwners = mutableSetOf<VideoAttachmentOwner>()
    private var selected: Session
    internal var journalWrites = 0L
        private set
    var state by mutableStateOf(Snapshot(null, VideoAttachmentOwner("initial", "initial"), 0, 0,
        emptyList(), false, false, false)); private set

    init {
        try {
            val rows = persistence.read()
            VideoHostDraftStore.validate(rows)
            rows.forEach { row ->
                val items = row.videos.mapTo(mutableListOf<Item>()) { Item.Ready(it.id, it) }
                repeat(row.blockedSlots) { items.add(Item.Failed(UUID.randomUUID().toString(), VideoAttachmentFailure.CANCELLED)) }
                sessions[row.conversation] = Session(row.conversation, row.owner, row.revision, row.fenced, items,
                    row.pendingDeletes.toMutableList(), row.mixedImageKey)
                reservedOwners.add(row.owner)
                recoveringOwners.add(row.owner)
            }
        } catch (_: Exception) {
            // An unreadable journal is NOT permission to generate fresh, sendable identities.
            storageFailed = true
        }
        selected = sessions.getOrPut(null) { fresh(null) }
        // Preserve the provisional slot, but never add a 513th row at startup.
        if (!storageFailed && reservedOwners.size < VideoHostDraftStore.MAX_DRAFTS &&
            reservedOwners.add(selected.owner)) persist()
        publish()
        // Every restored owner was committed before provider access. Its exact inventory can
        // therefore recover import->journal crashes without guessing acceptance from existence.
        if (!storageFailed) recoveringOwners.toList().forEach(::reconcile)
    }

    private fun checkThread() { check(Thread.currentThread() === thread) { "VideoChatHost is host-thread confined" } }
    private fun fresh(slot: String?) = Session(slot,
        VideoAttachmentOwner(slot ?: UUID.randomUUID().toString(), UUID.randomUUID().toString()),
        0, false, mutableListOf())
    private fun videos(target: Session) = target.items.filterIsInstance<Item.Ready>().map { it.video }
    private fun row(target: Session) = VideoHostDraftStore.Draft(target.slot, target.owner,
        target.revision, videos(target), target.fenced, target.items.count { it !is Item.Ready },
        target.pendingDeletes.toList(), target.mixedImageKey)
    private fun persist(rows: List<VideoHostDraftStore.Draft> = sessions.values.map(::row)): Boolean {
        if (storageFailed) return false
        val durable = rows.filter { it.owner in reservedOwners || it.fenced || it.videos.isNotEmpty() ||
            it.blockedSlots != 0 || it.pendingDeletes.isNotEmpty() || it.mixedImageKey != null }
        journalWrites++
        val saved = try { persistence.write(durable) } catch (_: Exception) { false }
        if (saved) {
            durable.mapTo(reservedOwners) { it.owner }
            compactPending = false
        }
        if (!saved) storageFailed = true
        return saved
    }
    private fun publish() {
        state = Snapshot(selected.slot, selected.owner, selected.revision, visit,
            Collections.unmodifiableList(ArrayList(selected.items)), selected.fenced, storageFailed, visible,
            selected.owner in recoveringOwners || selected.owner in deletingOwners, selected.submitting)
        runCatching { changed() }
    }
    private fun current(expected: Snapshot): Boolean = visible && !storageFailed && !selected.fenced &&
        selected.owner !in recoveringOwners && selected.owner !in deletingOwners &&
        expected.owner == selected.owner && expected.revision == selected.revision &&
        expected.conversation == selected.slot && expected.visit == visit
    private fun advance(target: Session) {
        if (target.revision >= Long.MAX_VALUE - 1) storageFailed = true else target.revision++
    }

    /**
     * Production lifecycle hook. Bind once per route view; close it synchronously on route
     * departure (even if the Activity stays started). Destruction is always a real departure.
     * Only launchSelection's exact, in-memory ticket may bridge ONE onStop/onStart pair.
     */
    fun bindLifecycle(owner: LifecycleOwner, onChanged: () -> Unit = {}): AutoCloseable {
        checkThread()
        check(lifecycleBinding == null)
        val observer = object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                if (lifecycleBinding !== this) return
                if (excursionStopped && excursion === picker && validSelection(picker)) {
                    val returned = returnedSelection
                    returnedSelection = null
                    excursion = null
                    excursionStopped = false
                    changed = onChanged
                    visible = true
                    persist(); publish()
                    if (returned != null) picked(returned.first, returned.second)
                } else attach(onChanged)
            }
            override fun onStop(owner: LifecycleOwner) {
                if (lifecycleBinding !== this) return
                if (!excursionStopped && excursion === picker && validSelection(picker)) {
                    excursionStopped = true
                    visible = false
                    changed = {}
                    // No imports are admitted while a picker is outstanding. Previews still
                    // obey the stop fence and cannot publish after this callback.
                    val signals = previews.toList()
                    previews.clear()
                    signals.forEach { runCatching { it.cancel() } }
                    publish()
                } else detach()
            }
            override fun onDestroy(owner: LifecycleOwner) {
                if (lifecycleBinding === this) {
                    lifecycleBinding = null
                    owner.lifecycle.removeObserver(this)
                    detach()
                }
            }
        }
        lifecycleBinding = observer
        owner.lifecycle.addObserver(observer)
        return AutoCloseable {
            checkThread()
            if (lifecycleBinding === observer) {
                lifecycleBinding = null
                owner.lifecycle.removeObserver(observer)
                detach()
            }
        }
    }

    private fun validSelection(selection: Selection?): Boolean = selection != null &&
        selection === picker && !storageFailed && !selected.fenced &&
        selection.identity === selected && selection.owner == selected.owner &&
        selection.revision == selected.revision && selection.visit == visit

    /** Arm immediately around the actual system-picker launch, not merely when requesting UI. */
    fun launchSelection(selection: Selection, launch: () -> Unit): Boolean {
        checkThread()
        if (!visible || !validSelection(selection) || excursion != null) return false
        excursion = selection
        return try { launch(); true } catch (_: Exception) { selectionLaunchFailed(selection); false }
    }

    fun attach(onChanged: () -> Unit = {}) {
        checkThread()
        val cancelledImports = invalidateVisit()
        changed = onChanged
        visible = true
        if (cancelledImports) persist()
        retryCleanup()
        publish()
    }

    /** Real route departure; use bindLifecycle for Activity stop/start picker excursions. */
    fun detach() {
        checkThread()
        visible = false
        changed = {}
        if (invalidateVisit()) persist()
        publish()
    }

    fun enter(conversation: String?) {
        checkThread()
        require(conversation == null || conversation.isNotBlank() && conversation.length <= 200)
        val cancelledImports = invalidateVisit()
        val existing = sessions[conversation]
        selected = existing ?: fresh(conversation).also { sessions[conversation] = it }
        // Even a first visit is transient. picked() commits slots before provider access.
        if (cancelledImports) persist()
        publish()
    }

    // Visit, picker and preview state are transient. Only cancelled imports change the
    // durable revision and quota slots. A normal route handoff needs no journal write.
    private fun invalidateVisit(): Boolean {
        draftCovers.evictAll()
        if (returnedSelection?.first === picker) picker = null
        returnedSelection = null
        excursion = null
        excursionStopped = false
        visit++
        // Leave a picker tombstone until its callback/launch failure consumes that exact ticket.
        // A -> B -> A is still a different visit, even with the same owner and revision.
        val target = selected
        val imports = target.imports.toMap()
        target.imports.clear()
        if (imports.isNotEmpty()) {
            target.items.replaceAll { item ->
                if (item.key in imports) Item.Failed(item.key, VideoAttachmentFailure.CANCELLED) else item
            }
            advance(target)
        }
        val signals = imports.values + previews.toList()
        previews.clear()
        // No host lock is held. Invalidate identity/state BEFORE invoking provider cancel listeners.
        signals.forEach { runCatching { it.cancel() } }
        return imports.isNotEmpty()
    }

    private fun hasJournalSlot() = selected.owner in reservedOwners ||
        reservedOwners.size < VideoHostDraftStore.MAX_DRAFTS

    // Queued originals are copied before replaceQueuedVideos. A crash during that
    // copy must still leave an owner whose private inventory can be reconciled.
    fun reserveQueuedCopy(expected: Snapshot): Boolean {
        checkThread()
        if (!current(expected) || !hasJournalSlot()) return false
        if (!reservedOwners.add(selected.owner)) return true
        if (persist()) return true
        publish()
        return false
    }

    fun replaceQueuedVideos(expected: List<VideoAttachment>, next: List<VideoAttachment>): Boolean {
        checkThread()
        if (!current(state) || !hasJournalSlot() || picker != null || selected.items.size != expected.size || videos(selected) != expected ||
            next.any { it.owner != selected.owner } || selected.revision >= Long.MAX_VALUE - 1) return false
        val replacement = row(selected).copy(revision = selected.revision + 1, videos = next)
        if (!persist(sessions.values.map { if (it === selected) replacement else row(it) })) {
            publish()
            return false
        }
        expected.forEach { if (it !in next) draftCovers.remove(it) }
        selected.items.clear()
        next.forEach { selected.items.add(Item.Ready(it.id, it)) }
        advance(selected)
        publish()
        return true
    }

    fun requestSelection(expected: Snapshot = state): Selection? {
        checkThread()
        if (selected.pendingDeletes.isNotEmpty()) {
            retryCleanup()
            return null
        }
        if (!current(expected) || !hasJournalSlot() || picker != null || selected.imports.isNotEmpty() || state.remaining <= 0) return null
        return Selection(selected, selected.owner, selected.revision, visit, state.remaining).also { picker = it }
    }

    fun selectionLaunchFailed(selection: Selection) {
        checkThread()
        if (picker === selection) {
            returnedSelection = null
            picker = null
            excursion = null
            excursionStopped = false
        }
    }

    /** Validate the captured ticket before any URI is passed to a provider. Oversized picks reject all. */
    fun picked(selection: Selection, uris: List<Uri>): Boolean {
        checkThread()
        if (picker !== selection || returnedSelection != null) return false
        if (!visible && excursionStopped && excursion === selection && validSelection(selection) &&
            uris.size <= selection.remaining && uris.size <= VideoHostDraftStore.MAX_VIDEOS - selected.items.size) {
            // ActivityResultRegistry can dispatch before this route's onStart observer.
            returnedSelection = selection to uris.toList()
            return true
        }
        returnedSelection = null
        picker = null
        excursion = null
        excursionStopped = false
        val target = selected
        if (!visible || storageFailed || target.fenced || selection.identity !== target ||
            selection.visit != visit || selection.revision != target.revision ||
            uris.size > selection.remaining || uris.size > VideoHostDraftStore.MAX_VIDEOS - target.items.size) return false
        if (uris.isEmpty()) return true
        if (!hasJournalSlot()) return false
        val work = uris.map { uri ->
            val key = UUID.randomUUID().toString()
            val signal = CancellationSignal()
            target.items.add(Item.Importing(key))
            target.imports[key] = signal
            Triple(key, signal, uri)
        }
        advance(target)
        // Persist the revision before granting provider access, even though URIs/pending work aren't saved.
        if (!persist()) {
            work.forEach { (key, signal, _) ->
                target.imports.remove(key)
                target.items.replaceAll { if (it.key == key) Item.Failed(key, VideoAttachmentFailure.STORAGE) else it }
                signal.cancel()
            }
            publish(); return false
        }
        val generation = visit
        work.forEach { (key, signal, uri) -> io.launch {
            var imported: VideoAttachment? = null
            var failure = VideoAttachmentFailure.SOURCE_UNAVAILABLE
            try { imported = media.import(target.owner, uri, signal) }
            catch (error: VideoAttachmentException) { failure = error.failure }
            catch (_: Exception) { /* Do not surface provider URIs, paths or exception messages. */ }
            withContext(hostDispatcher) {
                val video = imported
                val valid = visible && !storageFailed && !target.fenced && selected === target && visit == generation &&
                    target.imports[key] === signal && !signal.isCanceled
                target.imports.remove(key)
                if (!valid) {
                    if (video != null) delete(listOf(video))
                } else {
                    // The production importer creates this exact owner's immutable reference.
                    val owned = video?.takeIf { it.owner == target.owner }
                    target.items.replaceAll { item ->
                        if (item.key != key) item else if (owned != null) Item.Ready(key, owned) else Item.Failed(key, failure)
                    }
                    advance(target)
                    persist()
                }
                publish()
            }
        } }
        publish()
        return true
    }

    /** Failed/cancelled imports keep their quota slot until the user explicitly removes them. */
    fun remove(key: String, expected: Snapshot = state): Boolean {
        checkThread()
        val target = selected
        if (!current(expected)) {
            RuntimeDiagnostics.composerAttachments(AttachmentKind.VIDEO, AttachmentPhase.REMOVE_REJECTED,
                expected.owner.draftId, expected.revision, target = key, accepted = false, visible = visible)
            return false
        }
        val item = target.items.firstOrNull { it.key == key }
        if (item == null) {
            RuntimeDiagnostics.composerAttachments(AttachmentKind.VIDEO, AttachmentPhase.REMOVE_REJECTED,
                target.owner.draftId, target.revision, target = key, accepted = false, visible = visible)
            return false
        }
        target.items.remove(item)
        val signal = target.imports.remove(key)
        advance(target)
        if (item is Item.Ready) target.pendingDeletes.add(item.video)
        val saved = persist()
        if (saved && item is Item.Ready) draftCovers.remove(item.video)
        signal?.let { runCatching { it.cancel() } }
        if (saved) cleanup(target.owner)
        publish()
        RuntimeDiagnostics.composerAttachments(AttachmentKind.VIDEO, AttachmentPhase.REMOVE_APPLIED,
            target.owner.draftId, target.revision, target = key, accepted = saved, persisted = saved, visible = visible)
        return saved
    }

    /** Returns only a derivative tied to the original; never usable as a submission attachment. */
    suspend fun preview(video: VideoAttachment, maxEdge: Int = 512): VideoPreview? {
        checkThread()
        require(maxEdge in 1..1024)
        val target = selected
        val generation = visit
        if (!visible || storageFailed || video !in videos(target)) return null
        val signal = CancellationSignal()
        previews.add(signal)
        return try {
            val result = withContext(ioDispatcher) { media.preview(video, maxEdge, signal) }
            if (visible && selected === target && visit == generation && !signal.isCanceled &&
                video in videos(target) && result.original == video) result else null
        } catch (_: Exception) { null }
        finally { previews.remove(signal) }
    }

    /** The caller owns a preview-scoped lease; no source URI or private path escapes. */
    suspend fun openPreviewOriginal(video: VideoAttachment, expected: Snapshot,
        originals: MessageMediaOriginals): java.io.InputStream? = kotlinx.coroutines.coroutineScope {
        val signal = CancellationSignal()
        var opened: java.io.InputStream? = null
        val cancellation = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try { kotlinx.coroutines.awaitCancellation() } finally { signal.cancel() }
        }
        try {
            val admitted = withContext(hostDispatcher) {
                checkThread()
                if (!current(expected) || video !in videos(selected) || !originals.isOpen()) false
                else { previews.add(signal); true }
            }
            if (!admitted) return@coroutineScope null
            withContext(ioDispatcher) {
                opened = originals.retain(media.openOriginal(video, signal))
            }
            val current = withContext(hostDispatcher) {
                checkThread()
                current(expected) && video in videos(selected) && !signal.isCanceled && originals.isOpen()
            }
            if (!current) return@coroutineScope null
            opened.also { opened = null }
        } finally {
            cancellation.cancel()
            try { opened?.close() } finally {
                withContext(NonCancellable + hostDispatcher) { previews.remove(signal) }
            }
        }
    }

    /**
     * Fences + commits BEFORE calling the parent. The parent must not interpret this as acceptance.
     * A throwing callback may have committed, so its outcome is UNKNOWN.
     */
    fun mixedFenced(slot: String?): Boolean {
        checkThread()
        return sessions[slot]?.mixedImageKey != null
    }

    fun submit(text: String, expected: Snapshot = state, handoff: (VideoDraftRequest) -> Unit): VideoDraftRequest? =
        submitWithImages(text, expected, null, handoff)

    fun submitWithImages(text: String, expected: Snapshot, images: MixedVideoImages?,
        handoff: (VideoDraftRequest) -> Unit): VideoDraftRequest? {
        checkThread()
        if (!current(expected) || !state.canSubmit || picker != null) return null
        val target = selected
        if (images != null && images.conversation != target.slot) return null
        val request = VideoDraftRequest(target.slot, target.owner, target.revision, text, videos(target), images)
        target.mixedImageKey = images?.key
        target.fenced = true
        if (!persist()) { publish(); return null }
        target.submitting = true
        publish()
        try { handoff(request) } catch (_: Exception) {
            target.submitting = false
            publish() // The exact revision stays fenced as UNKNOWN.
        }
        return request
    }

    /** Recovery inspection only: these rows contain no text and must NEVER be resubmitted. */
    fun pendingRecovery(): List<VideoHostDraftStore.Draft> {
        checkThread()
        return Collections.unmodifiableList(sessions.values.filter { it.fenced }.map {
            row(it).let { saved -> saved.copy(videos = immutableVideos(saved.videos)) }
        })
    }

    /**
     * An exact authoritative receipt may settle while detached/on another route, or after restart.
     * UNKNOWN and malformed receipts grant NO deletion, revision change or resend authority.
     * ACCEPTED must use owner.conversationId, including when migrating the stable null slot.
     */
    fun settleSupplement(request: VideoDraftRequest, queued: Boolean): Boolean = applyReceipt(
        VideoDraftReceipt(request.conversation, request.owner, request.revision, request.videos,
            if (queued) VideoDraftOutcome.ACCEPTED else VideoDraftOutcome.REJECTED,
            if (queued) request.owner.conversationId else null))

    fun settle(receipt: VideoDraftReceipt): Boolean = applyReceipt(receipt)

    private fun applyReceipt(receipt: VideoDraftReceipt): Boolean {
        checkThread()
        if (storageFailed) return false
        val target = sessions[receipt.conversation] ?: return false
        if (!target.fenced) return false
        val request = VideoDraftRequest(target.slot, target.owner, target.revision, "", videos(target))
        if (!videoReceiptMatches(request, receipt)) return false
        if (receipt.outcome == VideoDraftOutcome.UNKNOWN) {
            target.submitting = false
            publish()
            return true
        }
        if (target.revision >= Long.MAX_VALUE - 1) return false
        val accepted = receipt.outcome == VideoDraftOutcome.ACCEPTED
        val destination = if (accepted) receipt.acceptedConversation else target.slot
        if (destination != target.slot && sessions[destination]?.let { it !== target } == true) return false
        if (accepted && target.mixedImageKey?.let { !acceptMixedImages(target.slot, it) } == true) return false
        val next = Session(destination, target.owner, target.revision + 1, false,
            if (accepted) mutableListOf() else target.items.toMutableList(),
            (target.pendingDeletes + if (accepted) request.videos else emptyList()).toMutableList())
        val rows = sessions.values.filter { it !== target }.map(::row) + row(next)
        if (!persist(rows)) { publish(); return false }
        sessions.remove(target.slot)
        sessions[destination] = next
        if (selected === target) {
            invalidateVisit()
            selected = next
        }
        // Never call discardUnreferenced(MessageVideoOwner, ...): published message assets are the parent's concern.
        if (accepted) cleanup(next.owner)
        publish()
        return true
    }

    /** Explicit/user retry plus attach/requestSelection retry; never a timer or age-based GC. */
    fun retryCleanup() {
        checkThread()
        if (storageFailed) return
        recoveringOwners.toList().forEach(::reconcile)
        // Snapshot only queued owners before launching work that may re-enter the host.
        sessions.values.mapNotNull { if (it.pendingDeletes.isEmpty()) null else it.owner }.forEach(::cleanup)
        publish()
    }

    // A persisted slot is its owner's conversation id or the provisional null slot.
    // Acceptance can move that draft between the two while IO is running. Never
    // match on the conversation alone: a different draft can occupy either slot.
    private fun session(owner: VideoAttachmentOwner): Session? =
        sessions[owner.conversationId]?.takeIf { it.owner == owner }
            ?: sessions[null]?.takeIf { it.owner == owner }

    private fun reconcile(owner: VideoAttachmentOwner) {
        if (storageFailed || !reconcilingOwners.add(owner)) return
        io.launch {
            val inventory = runCatching { media.list(owner) }.getOrNull()
            withContext(hostDispatcher) {
                reconcilingOwners.remove(owner)
                val target = session(owner)
                if (storageFailed || target == null) return@withContext
                // On error keep admission fenced and allow an explicit retry. A partial/foreign
                // inventory is never deletion authority. Protect Ready and UNKNOWN by ID, too.
                val ready = videos(target)
                if (inventory == null || inventory.any { it.owner != owner } ||
                    inventory.map { it.id }.distinct().size != inventory.size ||
                    inventory.any { asset -> ready.any { it.id == asset.id && it != asset } }) {
                    publish(); return@withContext
                }
                // Legacy installs can have 512 empty visits. Never discard an owner
                // based on its row alone: a copy may have crashed before publication.
                // No write per empty visit; compact verified rows together on drain.
                if (inventory.isEmpty() && target.items.isEmpty() && !target.fenced &&
                    target.mixedImageKey == null && target.pendingDeletes.isEmpty()) {
                    if (target.slot != null && reservedOwners.remove(owner)) compactPending = true
                    recoveringOwners.remove(owner)
                    if (compactPending && reconcilingOwners.isEmpty()) persist()
                    publish()
                    return@withContext
                }
                val protectedIds = ready.map { it.id }.toSet()
                inventory.filter { it.id !in protectedIds }.forEach { asset ->
                    if (target.pendingDeletes.none { it.id == asset.id }) target.pendingDeletes.add(asset)
                }
                // Commit exact orphan references BEFORE touching disk. Crashes before this
                // commit repeat the owner inventory; crashes after it repeat idempotent deletion.
                if (persist()) {
                    recoveringOwners.remove(owner)
                    cleanup(owner)
                }
                publish()
            }
        }
    }

    private fun delete(assets: List<VideoAttachment>) {
        if (storageFailed) return
        val owners = mutableSetOf<VideoAttachmentOwner>()
        assets.forEach { video ->
            val target = session(video.owner) ?: return@forEach
            if (videos(target).none { it.id == video.id } && target.pendingDeletes.none { it.id == video.id }) {
                target.pendingDeletes.add(video)
                owners.add(video.owner)
            }
        }
        if (owners.isNotEmpty() && persist()) owners.forEach(::cleanup)
    }

    private fun cleanup(owner: VideoAttachmentOwner) {
        val target = session(owner) ?: return
        if (storageFailed || owner in recoveringOwners || owner in deletingOwners || target.pendingDeletes.isEmpty()) return
        val pending = target.pendingDeletes.toList()
        // The committed queue alone grants deletion authority, not acceptance or resubmission.
        if (pending.any { asset -> videos(target).any { it.id == asset.id } }) return
        deletingOwners.add(owner)
        io.launch {
            val removed = pending.filter { video -> runCatching { media.remove(video) }.isSuccess }
            withContext(hostDispatcher) {
                deletingOwners.remove(owner)
                val latest = session(owner)
                if (!storageFailed && latest != null && removed.isNotEmpty()) {
                    latest.pendingDeletes.removeAll(removed.toSet())
                    persist()
                }
                // Failed records remain durable, without a tight retry loop. A later attach,
                // picker request, retryCleanup, or process restart retries the same references.
                publish()
            }
        }
    }
}
