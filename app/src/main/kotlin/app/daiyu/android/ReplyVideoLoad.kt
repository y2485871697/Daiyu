package app.daiyu.android

import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.media.video.AndroidVideoInspector
import app.daiyu.android.media.video.VideoAttachmentException
import app.daiyu.android.media.video.VideoAttachmentFailure
import java.io.IOException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Per tap, separate from the earlier model POST. Only bounded categories leave this object. */
internal class ReplyVideoLoad {
    enum class Phase { CACHE, ADDRESS, CONNECT, HEADERS, READ, WRITE, VERIFY, PREVIEW }
    enum class Reason(val hint: String) {
        CACHE("无法写入视频缓存"), ADDRESS("视频地址未通过安全检查"),
        DNS("视频域名解析失败"), DNS_BLOCKED("视频地址未通过公网检查"),
        TLS("视频安全连接失败"), TIMEOUT("视频下载超时"), CONNECT("无法连接视频服务器"),
        REDIRECT("视频地址要求跳转，未自动跟随"), DENIED("服务器拒绝访问视频"),
        MISSING("服务器找不到视频"), HTTP("服务器未返回完整视频"),
        ENCODING("视频响应编码不受支持"), EMPTY("服务器返回了空文件"),
        OVERSIZE("视频超过 96 MiB 下载上限"), INCOMPLETE("视频下载不完整"), READ("读取视频失败"),
        WEB_PAGE("视频地址返回了网页"), DATA("视频地址返回了数据而非视频"),
        FORMAT("无法识别视频格式"), TRACK("视频轨道校验失败"), SAMPLE("无法读取视频帧"),
        METADATA("视频信息校验失败"), FRAME("无法解码视频首帧"), LIMIT("视频超出播放限制"),
        PREVIEW("无法准备视频预览")
    }
    enum class Body { UNKNOWN, VIDEO, BINARY, HTML, JSON, OTHER }
    class Failure(val reason: Reason, val status: Int = -1) : IOException(reason.name) {
        val hint get() = reason.hint + if (status in 100..599 && status != 200) " (HTTP $status)" else ""
    }
    private val started = System.nanoTime()
    private val epoch = RuntimeDiagnostics.currentEpoch()
    var phase = Phase.CACHE
    var status = -1
    var declared = -1L
    var written = 0L
    var inspection: AndroidVideoInspector.Step? = null
    private var body = Body.UNKNOWN
    var resolved = false
    fun headers(code: Int, contentType: String?) {
        status = code
        phase = Phase.HEADERS
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        body = when {
            mime.isEmpty() -> Body.UNKNOWN
            mime.startsWith("video/") -> Body.VIDEO
            mime == "application/octet-stream" -> Body.BINARY
            mime == "text/html" -> Body.HTML
            mime == "application/json" || mime.endsWith("+json") -> Body.JSON
            else -> Body.OTHER
        }
    }
    fun classify(error: Exception): Failure {
        if (error is Failure) return error
        if (error is GenerationHttpStatusException) status = error.statusCode
        val reason = when {
            status in 300..399 -> Reason.REDIRECT
            status == 401 || status == 403 -> Reason.DENIED
            status == 404 || status == 410 -> Reason.MISSING
            status != -1 && status != 200 -> Reason.HTTP
            phase == Phase.CACHE || phase == Phase.WRITE -> Reason.CACHE
            phase == Phase.ADDRESS -> Reason.ADDRESS
            phase == Phase.PREVIEW -> Reason.PREVIEW
            phase == Phase.VERIFY -> when {
                (error as? VideoAttachmentException)?.failure == VideoAttachmentFailure.TOO_LARGE -> Reason.LIMIT
                inspection == AndroidVideoInspector.Step.TRACK -> Reason.TRACK
                inspection == AndroidVideoInspector.Step.SAMPLE -> Reason.SAMPLE
                inspection == AndroidVideoInspector.Step.METADATA -> Reason.METADATA
                inspection == AndroidVideoInspector.Step.FRAME -> Reason.FRAME
                body == Body.HTML -> Reason.WEB_PAGE
                body == Body.JSON -> Reason.DATA
                else -> Reason.FORMAT
            }
            error is UnknownHostException -> if (resolved) Reason.DNS_BLOCKED else Reason.DNS
            error is SSLException -> Reason.TLS
            error is java.io.InterruptedIOException -> Reason.TIMEOUT
            phase == Phase.CONNECT -> Reason.CONNECT
            error is java.net.ProtocolException || error is java.io.EOFException -> Reason.INCOMPLETE
            else -> Reason.READ
        }
        return Failure(reason, status)
    }
    fun record(reason: Reason?, info: app.daiyu.android.media.video.VideoMetadata? = null, rotation: Int? = null) {
        RuntimeDiagnostics.replyVideoLoad(epoch, phase, reason, status, declared, written, body, inspection,
            (System.nanoTime() - started) / 1_000_000, info, rotation)
    }
}
