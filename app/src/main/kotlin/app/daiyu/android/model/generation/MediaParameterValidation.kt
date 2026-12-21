package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import java.net.URI

internal fun mediaInputMode(video: Boolean, hasImage: Boolean) = when {
    video && hasImage -> "图生视频"
    video -> "文生视频"
    hasImage -> "图生图"
    else -> "文生图"
}

internal class MediaLookupFailure(message: String, val code: Code? = null,
    val durationGap: DurationGap? = null, val sizeGap: SizeGap? = null,
    val actionSyntax: ActionSyntax? = null, val fieldIssue: FieldIssue? = null) : Exception(message) {
    // Closed categories only. Never retain the publisher path, body or submitted values.
    enum class FieldRole { RATIO, RESOLUTION, DURATION, SIZE }
    enum class FieldGap { ABSENT, CASE_ONLY, LEAF_ONLY, PARTS_ONLY, SAMPLE_MODEL, SAMPLE_TYPE,
        DECLARED_TYPE, CITED_DECLARATION, CITED_VALUE }
    data class FieldIssue(val role: FieldRole, val gap: FieldGap, val nested: Boolean, val hasAllow: Boolean)

    companion object {
        fun fieldFailure(role: String, field: PublisherField, gap: FieldGap, hasAllow: Boolean): Nothing {
            // PublisherShape already validated the four semantic roles.
            val issue = FieldIssue(FieldRole.valueOf(role.uppercase()),gap,'.' in field.path,hasAllow)
            throw MediaLookupFailure("返回的参数范围或组合不符合格式要求", Code.LOOKUP_OPTIONS,fieldIssue = issue)
        }
    }

    // First non-JSON-whitespace token of the rejected terminal value, not a recovered action.
    enum class ActionSyntax { EMPTY, FENCE, ARRAY, QUOTED, OBJECT, OTHER }
    enum class SizeGap { NO_FIELD_VALUES, VALUE_MISMATCH, PARTIAL }
    // Local classification only. Do not retain the field, actual seconds, or a document excerpt.
    enum class DurationGap { OUTSIDE_FIELD, RANGE_MISS, VALUE_ABSENT }
}

internal object MediaSourceSyntax {
    private val SECRET = Regex("(?i)(?:^|[^a-z0-9])(?:sk-|AIza|Bearer[ +]|api[_-]?key[:=]|access[_-]?token[:=])")

    internal fun publicHost(host: String): Boolean = host.length in 4..253 &&
        host.matches(Regex("[A-Za-z0-9.-]+")) && URI("https://$host").host == host &&
        host.substringAfterLast('.', "").matches(Regex("[a-zA-Z]{2,63}")) &&
        host.substringAfterLast('.').lowercase() !in setOf("local", "internal", "localhost", "invalid", "test", "example", "onion", "lan")

    internal fun safeSource(url: String): Boolean {
        if (url.length > 1024 || SECRET.containsMatchIn(url)) return false
        val uri = URI(url)
        val site = uri.host?.lowercase() ?: return false
        if (!url.startsWith("https://") || !publicHost(site) || uri.rawAuthority != uri.host || uri.rawQuery != null ||
            uri.rawPath.length < 2 || uri.normalize() != uri || !url.matches(Regex("https://[A-Za-z0-9./_~#:-]+"))) return false
        return '.' in site && site.split('.').none { it.startsWith("xn--") } &&
            uri.rawPath.trim('/').isNotBlank() && !uri.rawPath.contains("//")
    }
}
