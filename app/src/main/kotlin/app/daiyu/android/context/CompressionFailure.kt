package app.daiyu.android.context

internal fun compressionFailureMessage(failure: Exception): String =
    (failure as? app.daiyu.android.domain.ModelRequestException)?.compressionMessage
        ?: failure.message?.takeIf(String::isNotBlank) ?: "压缩失败"
