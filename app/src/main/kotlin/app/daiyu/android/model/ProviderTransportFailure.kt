package app.daiyu.android.model

import app.daiyu.android.domain.ModelFailure
import app.daiyu.android.domain.ModelRequestException
import app.daiyu.android.domain.ModelRequestDiagnostic
import app.daiyu.android.domain.ModelTlsDiagnostic
import app.daiyu.android.domain.ModelTlsIssue
import app.daiyu.android.domain.ModelTlsStage
import java.io.Closeable

/** Keep provider-owned exception chains out of transport results, not caller failures. */
internal fun providerTransportFailure(failure: Exception, configuringRequest: Boolean,
    trace: ProviderRequestTrace? = null, connection: ModelHttpConnection? = null, codex: Boolean = false): Exception {
    val classified = when {
        failure is ModelRequestException -> ModelRequestException(
            if (failure.transportInterrupted) ModelFailure.NETWORK else failure.failure, failure.diagnostic)
        configuringRequest && (failure is IllegalArgumentException || failure is IllegalStateException || failure is SecurityException) ->
            ModelRequestException(ModelFailure.CONFIGURATION)
        failure is SecurityException -> ModelRequestException(ModelFailure.PERMISSION)
        failure is java.net.SocketTimeoutException -> ModelRequestException(ModelFailure.TIMEOUT)
        failure is javax.net.ssl.SSLException -> ModelRequestException(ModelFailure.TLS)
        failure is java.io.IOException -> ModelRequestException(ModelFailure.NETWORK)
        failure is org.json.JSONException -> ModelRequestException(ModelFailure.PROTOCOL)
        else -> failure
    }
    if (classified !is ModelRequestException || trace == null) return classified
    val diagnostic = (classified.diagnostic ?: ModelRequestDiagnostic()).copy(
        transport = trace.diagnostic(failure, classified.failure, tls = if (failure is javax.net.ssl.SSLException)
            ModelTlsDiagnostic(connection?.tlsStage ?: ModelTlsStage.UNKNOWN, tlsIssue(failure), codex) else null),
        postBodyBytes = trace.postBodyBytes.takeIf {
            classified.diagnostic?.rejection == app.daiyu.android.domain.RequestRejection.PAYLOAD_TOO_LARGE
        },
        providerDetail = trace.providerDetail(classified.diagnostic?.providerDetail))
    return ModelRequestException(classified.failure, diagnostic)
}

/** Inspect bounded local symptoms only. Never copy exception text, peer names or certificate material. */
private fun tlsIssue(failure: javax.net.ssl.SSLException): ModelTlsIssue {
    val causes = generateSequence<Throwable>(failure) { it.cause }.take(8).toList()
    fun contains(text: String) = causes.any { it.message?.take(512)?.contains(text, ignoreCase = true) == true }
    return when {
        causes.any { it is java.security.cert.CertificateExpiredException } -> ModelTlsIssue.CERTIFICATE_EXPIRED
        causes.any { it is java.security.cert.CertificateNotYetValidException } -> ModelTlsIssue.CERTIFICATE_NOT_YET_VALID
        contains("trust anchor for certification path not found") -> ModelTlsIssue.UNTRUSTED_CHAIN
        causes.any { it is java.security.cert.CertificateException || it is java.security.cert.CertPathValidatorException } ||
            contains("certificate verify failed") -> ModelTlsIssue.CERTIFICATE
        causes.any { it is javax.net.ssl.SSLPeerUnverifiedException } -> ModelTlsIssue.PEER_IDENTITY
        causes.any { it is java.net.SocketTimeoutException } || contains("timed out") -> ModelTlsIssue.TIMEOUT
        contains("connection reset") || contains("ECONNRESET") -> ModelTlsIssue.RESET
        causes.any { it is java.io.EOFException } || contains("connection closed") || contains("socket closed") ||
            contains("connection terminated") || contains("broken pipe") || contains("unexpected eof") -> ModelTlsIssue.CLOSED
        failure is javax.net.ssl.SSLProtocolException || contains("protocol version") -> ModelTlsIssue.PROTOCOL
        failure is javax.net.ssl.SSLHandshakeException -> ModelTlsIssue.HANDSHAKE
        else -> ModelTlsIssue.UNKNOWN
    }
}

/** A close failure must not be appended to a caller's exception by Closeable.use. */
internal inline fun <T : Closeable, R> T.useProviderResource(block: (T) -> R): R {
    var failed = false
    try {
        return block(this)
    } catch (failure: Throwable) {
        failed = true
        throw failure
    } finally {
        if (failed) {
            try { close() } catch (_: Exception) {}
        } else close()
    }
}

/** A fully decoded response is already confirmed; reader cleanup cannot reopen generation. */
internal inline fun <T : Closeable, R> T.useProviderResponse(block: (T) -> R): R {
    try { return block(this) } finally { try { close() } catch (_: Exception) {} }
}
