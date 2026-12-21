package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.model.LookupBrowserTrace
import app.daiyu.android.model.LookupBrowserTrace.SearchPhase
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MediaSearchEventsTest {
    private val marker = "omitted-material"
    private val request = Request.Builder().url("https://$marker.invalid/path?term=$marker").header("X-Test",marker).build()
    private val call = OkHttpClient().newCall(request) // Never enqueued or executed.

    @Test fun phasesAreObservationsOnlyAndNeverContainRequestData() {
        val attempt = LookupBrowserTrace.Attempt(LookupBrowserTrace.Page.REFERENCE)
        val listener = MediaSearchEvents(attempt)
        val response = Response.Builder().code(200).message(marker).protocol(Protocol.HTTP_1_1).request(request).build()
        fun observe(phase: SearchPhase) {
            val json = attempt.json()
            assertEquals(phase.name,json.getString("search_phase"))
            assertEquals("START",json.getString("stage"))
            assertFalse(json.toString().contains(marker))
        }
        listener.callStart(call); observe(SearchPhase.START)
        listener.dnsStart(call,marker); observe(SearchPhase.DNS)
        listener.connectStart(call,InetSocketAddress.createUnresolved(marker,443),Proxy.NO_PROXY); observe(SearchPhase.CONNECT)
        listener.secureConnectStart(call); observe(SearchPhase.TLS)
        listener.requestHeadersStart(call); observe(SearchPhase.SEND_HEADERS)
        listener.requestHeadersEnd(call,request); observe(SearchPhase.WAIT_HEADERS)
        listener.responseHeadersEnd(call,response); observe(SearchPhase.HEADERS)
        listener.responseBodyStart(call); observe(SearchPhase.BODY)
        listener.responseBodyEnd(call,1); observe(SearchPhase.BODY_END)
        assertFalse(LookupBrowserTrace.Attempt(LookupBrowserTrace.Page.DOCUMENT).json().has("search_phase"))
        assertFalse(call.isExecuted())
    }

    @Test fun publicTimeoutStopsBeforeAnotherIndexWithLastPhaseIntact() = runBlocking {
        val target = MediaTarget("novel-4.9","relay.domain.org","responses",true,false,"")
        val log = LookupBrowserTrace()
        var calls = 0
        val failure = runCatching {
            MediaSearchResults.research(target,marker,log) { _,_,a ->
                calls++
                MediaSearchEvents(a).connectStart(call,InetSocketAddress.createUnresolved(marker,443),Proxy.NO_PROXY)
                a.networkError(SocketTimeoutException(marker))
                null
            }
        }.exceptionOrNull()
        assertEquals(Code.LOOKUP_TIMEOUT,(failure as MediaLookupFailure).code)
        assertEquals(1,calls)
        val out = JSONObject().also(log::appendTo)
        val row = out.getJSONArray("browser_pages").getJSONObject(0)
        assertEquals("TIMEOUT",row.getString("stage"))
        assertEquals("CONNECT",row.getString("search_phase"))
        assertFalse(out.toString().contains(marker))
        assertFalse(call.isExecuted())
    }
}
