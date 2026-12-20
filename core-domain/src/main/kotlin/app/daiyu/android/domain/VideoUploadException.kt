package app.daiyu.android.domain

/** Auxiliary POST failures must never trigger chat reconnect, context repair or request replay. */
class VideoUploadException(
    val status: Int?,
    val provider: ModelProviderDetail? = null,
    val uploadField: Field? = null,
    val audio: Boolean = false,
    val gemini: Boolean = false,
) : Exception("Video upload failed") {
    enum class Field(val wireName: String) {
        FILE("file"), PURPOSE("purpose"), EXPIRES("expires_after"),
        ANCHOR("expires_after[anchor]"), SECONDS("expires_after[seconds]")
    }

    val detailedMessage: String get() = buildString {
        val kind = if (audio) "音频" else "视频"
        append("${kind}上传失败（")
        append(if (gemini) "Gemini Files" else "POST /files")
        status?.let { append(" · HTTP $it") }
        append("）\n")
        append(when (status ?: -1) {
            -1 -> "未取得有效的 HTTP 状态，无法确认上传结果。"
            in 200..299 -> "服务商返回的文件回执无法读取或校验未通过。"
            in 300..399 -> "上传接口返回重定向，未跟随跳转。"
            401, 403 -> "服务商拒绝访问文件接口，请检查认证和上传权限。"
            413 -> "上传请求超过服务商允许的大小。"
            429 -> "文件接口限制请求，请检查频率或额度。"
            in 500..599 -> "文件接口发生服务端错误。"
            else -> "服务商拒绝了${kind}上传请求。"
        })
        append("本次模型请求尚未发送。")
        uploadField?.let { append("\n涉及字段：${it.wireName}") }
        provider?.code?.let { append("\n错误码：$it") }
        provider?.type?.takeUnless { it == provider?.code }?.let { append("\n错误类型：$it") }
        provider?.message?.let { append("\n服务商说明：$it") }
        if (status != null && status in 400..599 && provider?.message == null)
            append("\n未取得可安全显示的服务商说明。")
        provider?.requestId?.let { append("\n请求 ID：$it") }
    }
}
