package app.daiyu.android.appearance

import app.daiyu.android.domain.appearance.IconSyncFailure
import app.daiyu.android.domain.appearance.IconSyncResult
import app.daiyu.android.domain.appearance.DaiyuIconCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IconSyncFeedbackTest {
    @Test fun exceptionWithoutMessageIsReported() {
        assertEquals("RuntimeException", iconSyncFailureMessage(Result.failure(RuntimeException())))
    }

    @Test fun failureDetailsAreReported() {
        val receipt = IconSyncResult(true, DaiyuIconCatalog.defaultEntry,
            listOf(IconSyncFailure("persist", null, "保存失败")))
        assertEquals("保存失败", iconSyncFailureMessage(Result.success(receipt)))
    }

    @Test fun incompleteReceiptWithoutDetailsIsReported() {
        assertEquals("桌面图标尚未应用", iconSyncFailureMessage(Result.success(
            IconSyncResult(false, DaiyuIconCatalog.defaultEntry))))
    }

    @Test fun completeReceiptHasNoFailure() {
        assertNull(iconSyncFailureMessage(Result.success(IconSyncResult(true, DaiyuIconCatalog.defaultEntry))))
    }
}
