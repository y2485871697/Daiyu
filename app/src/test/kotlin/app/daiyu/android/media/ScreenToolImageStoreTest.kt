package app.daiyu.android.media

import android.graphics.Bitmap
import app.daiyu.android.gui.GuiScreenshot
import app.daiyu.android.gui.GuiScreenToolFactory
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [30])
class ScreenToolImageStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private fun image(): GuiScreenshot {
        val bitmap = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        return GuiScreenshot("capture", 4, 3, bytes, observationBound = false, visualPackage = "sample.app")
    }
    private fun write(store: ScreenToolImageStore, image: GuiScreenshot, conversation: String = "c", call: String = "call", run: String = "r") =
        store.receipt(conversation, run, call, image, GuiScreenToolFactory.screenshotJson(image))

    @Test fun onePrivatePngAndSmallReceiptAreIdempotentAndBoundToOwner() {
        val root = folder.newFolder(); val store = ScreenToolImageStore(root); val image = image()
        val receipt = write(store, image)
        assertFalse(receipt.contains("data_base64")); assertTrue(receipt.length < 1024)
        assertEquals(receipt, write(store, image)); assertEquals(1, root.walkTopDown().count { it.extension == "png" })
        assertArrayEquals(image.png, store.read("c", "call", receipt, "r"))
        assertNull(store.read("other", "call", receipt)); assertNull(store.read("c", "other", receipt))
        assertNull(store.read("c", "call", receipt, "other"))
        assertNotNull(NativeScreenImage.parse("screen", """{"operation":"screenshot"}""", receipt) { store.read("c", "call", it) })
    }
    @Test fun damagedFileAndTamperedReferenceCannotBecomeInput() {
        val root = folder.newFolder(); val store = ScreenToolImageStore(root); val receipt = write(store, image())
        val changed = JSONObject(receipt).apply { getJSONObject("image_asset").put("sha256", "0".repeat(64)) }.toString()
        assertNull(store.read("c", "call", changed))
        root.walkTopDown().single { it.extension == "png" }.writeBytes(ByteArray(40))
        assertNull(store.read("c", "call", receipt))
    }
    @Test fun theSameCallCannotPublishDifferentPixels() {
        val root = folder.newFolder(); val store = ScreenToolImageStore(root); val image = image(); write(store, image)
        val changed = image.copy(png = image.png.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() })
        assertThrows(IllegalArgumentException::class.java) { write(store, changed) }
        assertEquals(1, root.walkTopDown().count { it.extension == "png" })
    }
    @Test fun deletionAndOrphanCleanupPreserveRetainedConversation() {
        val root = folder.newFolder(); val store = ScreenToolImageStore(root); val image = image()
        val first = write(store, image); val second = write(store, image, "keep")
        store.deleteOrphanConversations(setOf("keep"))
        assertNull(store.read("c", "call", first)); assertArrayEquals(image.png, store.read("keep", "call", second))
        store.deleteConversation("keep"); assertEquals(0, root.walkTopDown().count { it.extension == "png" })
    }
    @Test fun symlinkAtAssetFileIsRejectedWithoutReadingOutside() {
        val root = folder.newFolder(); val store = ScreenToolImageStore(root); val receipt = write(store, image())
        val asset = root.walkTopDown().single { it.extension == "png" }
        val outside = folder.newFile(); outside.writeBytes(asset.readBytes()); assertTrue(asset.delete())
        Files.createSymbolicLink(asset.toPath(), outside.toPath())
        assertNull(store.read("c", "call", receipt)); assertTrue(outside.exists())
    }
    @Test fun finishRunDeletesOnlyOwnedOperationCapturesAndKeepsOtherRunsAndSavedPreviews() {
        val root = folder.newFolder(); val oldStore = ScreenToolImageStore(root); val image = image()
        val saved = write(oldStore, image, call = "saved")
        val store = ScreenToolImageStore(root)
        val reused = write(store, image, call = "saved")
        assertFalse(JSONObject(reused).getJSONObject("image_asset").getBoolean("temporary"))
        val receipt = write(store, image)
        val otherRun = write(store, image, run = "other")
        val otherConversation = write(store, image, conversation = "other")
        val parsed = NativeScreenImage.parse("screen", """{"operation":"screenshot"}""", receipt) { store.read("c", "call", it) }!!
        assertEquals(1, store.finishRun("c", "r"))
        assertNull(store.read("c", "call", receipt))
        assertArrayEquals(image.png, parsed.bytes)
        assertArrayEquals(image.png, store.read("c", "saved", saved))
        assertArrayEquals(image.png, store.read("c", "call", otherRun))
        assertArrayEquals(image.png, store.read("other", "call", otherConversation))
        assertEquals(3, root.walkTopDown().count { it.extension == "png" })
    }

    @Test fun clearedMarkerSurvivesReopenAndRunCannotPublishLateCaptures() {
        val root = folder.newFolder(); val store = ScreenToolImageStore(root); val image = image()
        val receipt = write(store, image)
        assertTrue(JSONObject(receipt).getJSONObject("image_asset").getBoolean("temporary"))
        assertFalse(store.wasCleared("c", "r")); assertEquals(1, store.finishRun("c", "r"))
        assertEquals(0, store.finishRun("c", "r"))
        val reopened = ScreenToolImageStore(root)
        assertTrue(reopened.wasCleared("c", "r")); assertFalse(reopened.wasCleared("other", "r"))
        assertNull(reopened.read("c", "call", receipt))
        assertThrows(IllegalStateException::class.java) { write(reopened, image) }
        assertEquals(0, root.walkTopDown().count { it.extension == "png" })
    }

    @Test fun invalidMetadataDoesNotWriteAndUncommittedReceiptStillBelongsToRunCleanup() {
        val root = folder.newFolder(); val store = ScreenToolImageStore(root); val image = image()
        assertThrows(org.json.JSONException::class.java) { store.receipt("c", "r", "bad", image, "not json") }
        assertEquals(0, root.walkTopDown().count { it.extension == "png" || it.extension == "pending" })
        write(store, image)
        assertEquals(1, store.finishRun("c", "r"))
        assertEquals(0, root.walkTopDown().count { it.extension == "png" || it.extension == "pending" })
    }

    @Test fun cleanupRefusesSymlinkAndCanRetryWithoutTouchingExternalFile() {
        val root = folder.newFolder(); val store = ScreenToolImageStore(root); write(store, image())
        val asset = root.walkTopDown().single { it.extension == "png" }
        val outside = folder.newFile(); outside.writeBytes(asset.readBytes()); assertTrue(asset.delete())
        Files.createSymbolicLink(asset.toPath(), outside.toPath())
        assertThrows(ImageAttachmentException::class.java) { store.finishRun("c", "r") }
        assertFalse(store.wasCleared("c", "r")); assertTrue(outside.isFile)
        Files.delete(asset.toPath())
        assertEquals(1, store.finishRun("c", "r")); assertTrue(store.wasCleared("c", "r")); assertTrue(outside.isFile)
    }

    @Test fun corruptMarkerDoesNotClaimCleanupAndMissingImageAloneIsNotCleared() {
        val root = folder.newFolder(); val store = ScreenToolImageStore(root); val receipt = write(store, image())
        assertTrue(root.walkTopDown().single { it.extension == "png" }.delete())
        assertNull(store.read("c", "call", receipt)); assertFalse(store.wasCleared("c", "r"))
        store.finishRun("c", "r")
        root.walkTopDown().single { it.extension == "cleared" }.writeText("corrupt")
        assertFalse(store.wasCleared("c", "r"))
        assertThrows(IllegalStateException::class.java) { write(store, image(), call = "late") }
    }

    @Test fun reusedSavedPreviewRemainsReadableButFinishedRunCannotCreateAnotherImage() {
        val root = folder.newFolder(); val oldStore = ScreenToolImageStore(root); val image = image()
        val saved = write(oldStore, image)
        val store = ScreenToolImageStore(root); val reused = write(store, image)
        assertFalse(JSONObject(reused).getJSONObject("image_asset").getBoolean("temporary"))
        assertEquals(0, store.finishRun("c", "r"))
        assertTrue(store.wasCleared("c", "r")); assertArrayEquals(image.png, store.read("c", "call", saved))
        assertThrows(IllegalStateException::class.java) { write(store, image, call = "late") }
    }

    @Test fun repeatedFileReceiptPreservesSnapshotAndRejectsDifferentContent() {
        val store = ScreenToolImageStore(folder.newFolder())
        val original = image().png
        val first = original.copyOf()
        val receipt = store.fileReceipt("c", "r", "frame", first)
        first.fill(0)
        val retry = original.copyOf()
        assertEquals(receipt, store.fileReceipt("c", "r", "frame", retry))
        retry.fill(0)
        val different = original.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
        assertNotNull(NativeFileImage.pngDimensions(different))
        assertThrows(IllegalArgumentException::class.java) { store.fileReceipt("c", "r", "frame", different) }
        val read = requireNotNull(store.read("c", "frame", receipt, "r"))
        assertArrayEquals(original, read)
        read.fill(0)
        assertArrayEquals(original, store.read("c", "frame", receipt, "r"))
        assertEquals(1, store.finishRun("c", "r"))
        assertNull(store.read("c", "frame", receipt, "r"))
    }

    @Test fun fileImagesRequireTheCurrentLiveRunAndNeverMasqueradeAsScreen() {
        val root = folder.newFolder()
        val store = ScreenToolImageStore(root)
        val bytes = image().png
        val receipt = store.fileReceipt("c", "r", "frame", bytes)
        assertEquals(0, root.walkTopDown().count { it.extension == "png" })
        val args = """{"path":"/tmp/daiyu-video-fixture/frame.png"}"""
        assertFalse(receipt.contains("data_base64"))
        assertFalse(receipt.contains("/tmp/"))
        assertArrayEquals(bytes, store.read("c", "frame", receipt, "r"))
        assertNull(store.read("c", "frame", receipt))
        assertNull(store.read("c", "frame", receipt, "other"))
        assertNull(store.read("other", "frame", receipt, "r"))
        assertNull(store.read("c", "other", receipt, "r"))
        assertNotNull(NativeFileImage.parse("read_image", args, receipt) { store.read("c", "frame", it, "r") })
        assertNull(NativeScreenImage.parse("read_image", args, receipt) { store.read("c", "frame", it, "r") })
        assertNull(ScreenToolImageStore(root).read("c", "frame", receipt, "r"))
        assertEquals(1, store.finishRun("c", "r"))
        assertEquals(0, store.finishRun("c", "r"))
        assertNull(store.read("c", "frame", receipt, "r"))
        val reopened = ScreenToolImageStore(root)
        assertTrue(reopened.wasCleared("c", "r"))
        assertNull(reopened.read("c", "frame", receipt, "r"))
        assertThrows(IllegalStateException::class.java) { reopened.fileReceipt("c", "r", "late", bytes) }
        assertEquals(1, root.walkTopDown().count { it.extension == "cleared" && it.length() == 0L })
        assertEquals(0, root.walkTopDown().count { it.extension == "png" || it.extension == "pending" })
    }

    @Test fun fileImageMetadataRejectsInlineDataForeignFieldsAndInvalidPngHeaders() {
        val store = ScreenToolImageStore(folder.newFolder())
        val bytes = image().png
        val receipt = store.fileReceipt("c", "r", "frame", bytes)
        val args = """{"path":"/tmp/frame.png"}"""
        for (field in listOf("data_base64", "capture_id", "observation_id", "url")) {
            assertNull(NativeFileImage.metadata("read_image", args, JSONObject(receipt).put(field, "forged").toString()))
        }
        assertNull(NativeFileImage.metadata("screen", args, receipt))
        assertNull(NativeFileImage.metadata("read_image", "{}", receipt))
        assertNull(NativeFileImage.pngDimensions(bytes.copyOf(20)))
        assertNull(NativeFileImage.pngDimensions(bytes.copyOf().also { it[0] = 0 }))
        val wrongSize = JSONObject(receipt).put("width", 99).toString()
        assertNull(NativeFileImage.parse("read_image", args, wrongSize) { store.read("c", "frame", receipt, "r") })
        val tampered = JSONObject(receipt).apply { getJSONObject("image_asset").put("sha256", "0".repeat(64)) }.toString()
        assertNull(store.read("c", "frame", tampered, "r"))
        store.finishRun("c", "r")
    }

}
