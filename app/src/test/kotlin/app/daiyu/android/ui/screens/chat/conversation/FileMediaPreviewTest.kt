package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.delivery.DeliveryFile
import app.daiyu.android.delivery.DeliveryRequest
import app.daiyu.android.delivery.NamedFile
import app.daiyu.android.ui.media.withChatMediaPreviewVideo
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class FileMediaPreviewTest {
    @get:Rule val temp = TemporaryFolder()
    @Before fun installMain() { Dispatchers.setMain(Dispatchers.Unconfined) }
    @After fun resetMain() { Dispatchers.resetMain() }

    private fun file(path: String) = DeliveryFile(DeliveryRequest(path, ""), 3, "1".repeat(64))
    private fun staged(name: String) = File(temp.newFolder(), name).apply { writeBytes(byteArrayOf(9, 2, 4)) }

    @Test fun mixedCardOpensTappedPageAndKeepsDuplicateNamesDistinct() = runBlocking {
        val a = file("a/photo.png")
        val b = file("b/photo.png")
        val movie = file("movie.MP4")
        val reads = mutableListOf<DeliveryFile>()
        val selection = requireNotNull(fileMediaSelection(movie,
            listOf(file("a.pdf"), a, file("song.mp3"), file("x.ts"), b, movie, file("a.apk"))) {
            reads.add(it)
            staged(it.name)
        })
        assertEquals(2, selection.initialIndex)
        assertEquals(listOf("image/png", "image/png", "video/mp4"), selection.gallery.map { it.mimeType })
        assertEquals(3, selection.gallery.map { it.key }.distinct().size)
        assertNull(selection.gallery.last().loadImage(1024))
        assertTrue(reads.isEmpty())
        requireNotNull(selection.gallery[1].openOriginal()).use { assertEquals("photo.png", it.displayName) }
        assertEquals(listOf(b), reads)
    }

    @Test fun missingOrNonMediaSelectionNeverFallsThroughToFirstImage() {
        val photo = file("one.jpg")
        val note = file("note.md")
        for (target in listOf(note, file("missing.mov"))) {
            assertNull(fileMediaSelection(target, listOf(note, photo)) { error("must not read") })
        }
    }

    @Test fun supportedContainersRouteToGalleryEvenWithMissingPlatformMime() {
        for (ext in listOf("mp4", "m4v", "mov", "3gp", "avi", "mkv", "webm")) {
            assertTrue(requireNotNull(file("movie.$ext").galleryMime).startsWith("video/"))
        }
        for (ext in listOf("png", "jpg", "jpeg", "webp", "gif", "heic", "heif", "bmp", "avif")) {
            assertTrue(requireNotNull(file("photo.$ext").galleryMime).startsWith("image/"))
        }
    }

    @Test fun workspaceSingleItemUsesFreshVerifiedOriginalAndDiscardsOnClose() = runBlocking {
        val photo = object : NamedFile { override val name = "photo.JPG" }
        val files = mutableListOf<File>()
        val selection = requireNotNull(fileMediaSelection(photo, listOf(photo)) {
            staged(it.name).also { copy -> files.add(copy) }
        })
        val page = selection.gallery.single()
        repeat(2) {
            requireNotNull(page.openOriginal()).use { source ->
                assertEquals("image/jpeg", source.mimeType)
                assertArrayEquals(byteArrayOf(9, 2, 4), source.stream.readBytes())
            }
            assertFalse(files.last().parentFile!!.exists())
        }
        assertEquals(2, files.distinct().size)
    }

    @Test fun failedOriginalOpenDiscardsStagingFolder() = runBlocking {
        val photo = file("photo.png")
        val missing = File(temp.newFolder(), photo.name)
        val page = requireNotNull(fileMediaSelection(photo, listOf(photo)) { missing }).gallery.single()
        try { page.openOriginal(); fail("missing file") } catch (_: IOException) { }
        assertFalse(missing.parentFile!!.exists())
    }

    @Test fun videoPlaysVerifiedCopyWithoutRestagingAndReleasesItAfterStop() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val movie = file("clip.mov")
        val copy = staged(movie.name)
        val item = requireNotNull(fileMediaSelection(movie, listOf(movie)) { copy }).gallery.single()
        val started = CompletableDeferred<File>()
        var stoppedWithCopy = false
        val playback = launch {
            withChatMediaPreviewVideo(context, item) { playbackFile ->
                try { started.complete(playbackFile); awaitCancellation() }
                finally { stoppedWithCopy = playbackFile.exists() }
            }
        }
        assertEquals(copy, started.await())
        playback.cancelAndJoin()
        assertTrue(stoppedWithCopy)
        assertFalse(copy.parentFile!!.exists())
    }
}
