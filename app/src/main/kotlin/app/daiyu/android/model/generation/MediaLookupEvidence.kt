package app.daiyu.android.model.generation

import java.net.URI

internal fun mediaInputMode(video: Boolean, hasImage: Boolean) = when {
    video && hasImage -> "图生视频"
    video -> "文生视频"
    hasImage -> "图生图"
    else -> "文生图"
}

/** The URL came from a completed search or direct document read. That fact alone does not identify the publisher.
 * Keep rows private until the exact result is accepted. No domain-wide approval or model-supplied flag. */
internal class MediaLookupEvidence(
    private val target: MediaTarget, private val rows: MediaCapabilities, val byCitation: Boolean, val document: Boolean = false,
    val publisher: PublisherShape? = null, val policy: MediaDocumentPolicy = MediaDocumentPolicy(),
) {
    val source get() = rows.source
    val domain = requireNotNull(URI(source).host)
    val mode = mediaInputMode(target.video, target.hasImage)
    private val verified = !document && !byCitation && GrokVideoReference.eligible(target.model, target.video) &&
        GrokVideoReference.accepts(source, target.hasImage, target.model)
    private var consumed = false

    fun verifiedOnly(): MediaCapabilities? = if (verified && !consumed) rows else null

    fun resolve(current: MediaTarget, accepted: Boolean): MediaCapabilities? {
        if (consumed) return null
        consumed = true
        return rows.takeIf { accepted && current == target }
    }
}
