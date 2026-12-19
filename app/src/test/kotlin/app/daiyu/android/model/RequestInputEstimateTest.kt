package app.daiyu.android.model

import app.daiyu.android.domain.ModelEvent
import app.daiyu.android.domain.ModelPort
import app.daiyu.android.domain.ModelRequestException
import app.daiyu.android.storage.ModelSettings
import org.junit.Assert.*
import org.junit.Test
import java.net.URL
import javax.net.ssl.HttpsURLConnection

class RequestInputEstimateTest {
    @Test fun rejectedConnectionProducesNoLocalInputEventForAnyProtocol() {
        for ((protocol, endpoint) in listOf(
            ProviderProtocol.RESPONSES to "https://api.openai.com/v1/responses",
            ProviderProtocol.MESSAGES to "https://api.anthropic.com/v1/messages",
            ProviderProtocol.CHAT_COMPLETIONS to "https://api.openai.com/v1/chat/completions",
            ProviderProtocol.GEMINI to "https://generativelanguage.googleapis.com/v1beta",
        )) {
            val settings = ModelSettings(endpoint, "fixture", "synthetic-key", false, protocol = protocol)
            var attempts = 0
            val reject: (URL) -> HttpsURLConnection = { attempts++; throw SecurityException() }
            val port: ModelPort = when (protocol) {
                ProviderProtocol.RESPONSES -> ResponsesModel(settings, reject)
                ProviderProtocol.MESSAGES -> MessagesModel(settings, reject)
                else -> NativeCompletionModel(settings, reject)
            }
            val session = port.open(emptyList())
            val events = mutableListOf<ModelEvent>()
            assertThrows(ModelRequestException::class.java) { session.next(emptyList(), events::add) }
            assertTrue(protocol.name, events.isEmpty())
            assertThrows(IllegalStateException::class.java) { session.next(emptyList(), events::add) }
            assertEquals(1, attempts)
        }
    }
}
