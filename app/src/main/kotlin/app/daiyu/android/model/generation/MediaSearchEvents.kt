package app.daiyu.android.model.generation

import app.daiyu.android.model.LookupBrowserTrace.Attempt
import app.daiyu.android.model.LookupBrowserTrace.SearchPhase
import java.net.InetSocketAddress
import java.net.Proxy
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Request
import okhttp3.Response

/** Search only. Never retain a call, address, query, header or exception. Diagnostic
 * phases do not replace the transport result or change its cancellation policy. */
internal class MediaSearchEvents(private val attempt: Attempt) : EventListener() {
    override fun callStart(call: Call) { attempt.searchPhase = SearchPhase.START }
    override fun dnsStart(call: Call, domainName: String) { attempt.searchPhase = SearchPhase.DNS }
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        attempt.searchPhase = SearchPhase.CONNECT
    }
    override fun secureConnectStart(call: Call) { attempt.searchPhase = SearchPhase.TLS }
    override fun requestHeadersStart(call: Call) { attempt.searchPhase = SearchPhase.SEND_HEADERS }
    override fun requestHeadersEnd(call: Call, request: Request) { attempt.searchPhase = SearchPhase.WAIT_HEADERS }
    override fun responseHeadersEnd(call: Call, response: Response) { attempt.searchPhase = SearchPhase.HEADERS }
    override fun responseBodyStart(call: Call) { attempt.searchPhase = SearchPhase.BODY }
    override fun responseBodyEnd(call: Call, byteCount: Long) { attempt.searchPhase = SearchPhase.BODY_END }
}
