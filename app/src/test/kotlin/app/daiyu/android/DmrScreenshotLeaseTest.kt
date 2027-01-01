package app.daiyu.android

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import app.daiyu.android.domain.MessageImageOwner
import app.daiyu.android.domain.MessageImageReference
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrBook
import app.daiyu.android.ui.media.ThumbnailCache
import app.daiyu.android.ui.media.ThumbnailPins
import app.daiyu.android.ui.screens.chat.conversation.ArchiveThumbnails
import app.daiyu.android.ui.screens.chat.conversation.MessageImageLoader
import app.daiyu.android.ui.screens.chat.conversation.MessageImageUi
import kotlinx.coroutines.CancellationException
import app.daiyu.android.ui.screens.chat.conversation.WorkStepOwnerUi
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class DmrScreenshotLeaseTest {
    @Test fun evictionClosesOnlyTheCacheReaderWhileTheDisplayedBitmapRemainsBorrowed() {
        val cache = ToolScreenshotPreviewCache()
        val key = ToolScreenshotPreviewCache.Key(WorkStepOwnerUi("conversation", "run", "message"), "call", 1, 2)
        val image = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888)
        cache.put(key, image, false)
        val original = checkNotNull(cache[key])
        checkNotNull(original.borrow()).use { pin ->
            cache.put(key, null, true)
            assertNull(original.borrow())
            val replacement = checkNotNull(cache[key])
            val next = key.copy(dataRevision = 3)
            cache.put(next, image, false)
            assertNull(cache[key])
            assertNull(replacement.borrow())
            val current = checkNotNull(cache[next])
            cache.clear()
            assertNull(current.borrow())
            pin.share().close()
            assertSame(image, original.image)
            assertFalse(image.isRecycled)
        }
        assertFalse(image.isRecycled)
    }

    @Test fun inlineReplacementCanNeverClaimAnOldTilesPixelsOrRecycleThemOnTrim() {
        val frame = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val first = frame.asImageBitmap()
        val second = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).asImageBitmap()
        val charge = 128L + frame.allocationByteCount
        val book = DmrBook(12 * charge)
        var requests = 0
        val cache = object : ThumbnailCache<String, ImageBitmap>(1024, reserve = { bytes, owner ->
            requests++
            book.cache(DmrArea.IMAGE, bytes, owner)
        }) {
            override fun pixels(value: ImageBitmap) = value
        }
        try {
            cache.put("k", first)
            cache.put("k", first)
            assertEquals(1, requests)
            assertNull(cache.borrow("k", second))
            checkNotNull(cache.borrow("k", first)).use {
                cache.put("k", second)
                assertNull(cache.get("k"))
                cache.trimOptional()
                assertNull(book.cache(DmrArea.PAGE, charge))
                assertFalse(frame.isRecycled)
            }
            cache.put("k", second)
            assertSame(second, cache.get("k"))
            assertNull(cache.borrow("k", first))
        } finally { cache.evictAll() }
        checkNotNull(book.cache(DmrArea.PAGE, charge)).close()
        assertFalse(frame.isRecycled)
    }

    @Test fun archiveTrimDefersToBothVisitsAndTheLastComposedTile() {
        val owner = MessageImageOwner("c", "m")
        val ref = MessageImageReference(owner, "00000000-0000-0000-0000-000000000001", "image/png",
            10, "a".repeat(64), 4, 3)
        val original = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888)
        val pixels = original.asImageBitmap()
        val batch = ImageChatHost.QueuedThumbnails(mapOf(ref to pixels), emptyMap())
        val charge = 128L + original.allocationByteCount
        val book = DmrBook(12 * charge)
        var cancelled = false
        try {
            ArchiveThumbnails.retain(batch, { if (cancelled) throw CancellationException() }) {
                cancelled = true
                book.cache(DmrArea.IMAGE, it)
            }
            fail("cancelled batch was installed")
        } catch (_: CancellationException) { /* reservation must be returned */ }
        val cache = checkNotNull(ArchiveThumbnails.retain(batch, {}) { book.cache(DmrArea.IMAGE, it) })
        var current = true
        val source = object : MessageImageLoader, ThumbnailPins {
            override fun acceptsArchive(owner: String) = current && owner == "c"
            override fun borrow(media: Any, image: ImageBitmap) = null
            override suspend fun load(expectedOwner: MessageImageOwner, reference: MessageImageReference, maxEdge: Int) =
                error("a cache probe started IO")
        }
        val lookup = cache.loader("c", source)
        val pins = lookup as ThumbnailPins
        cache.mount(); cache.mount()
        assertNull(lookup.cached(owner, ref, 3))
        assertNull(lookup.cached(owner.copy(messageId = "other"), ref, 4))
        current = false
        assertNull(lookup.cached(owner, ref, 4))
        current = true
        checkNotNull(pins.borrow(MessageImageUi(owner, ref), pixels)).use {
            cache.trimOptional(); cache.unmount()
            assertSame(pixels, lookup.cached(owner, ref, 4))
            cache.unmount()
            assertNull(lookup.cached(owner, ref, 4))
            assertNull(book.cache(DmrArea.PAGE, charge))
        }
        checkNotNull(book.cache(DmrArea.PAGE, charge)).close()
        assertFalse(original.isRecycled)
    }
}
