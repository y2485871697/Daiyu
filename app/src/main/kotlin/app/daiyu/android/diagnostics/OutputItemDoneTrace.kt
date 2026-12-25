package app.daiyu.android.diagnostics

import app.daiyu.android.domain.ModelStreamStage
import app.daiyu.android.domain.ModelTransportDiagnostic
import org.json.JSONObject

/** Persist only fixed classifications and field counts, never the rejected item or exception text. */
internal fun JSONObject.putOutputItemDone(transport: ModelTransportDiagnostic) {
    if (transport.streamStage != ModelStreamStage.OUTPUT_ITEM_STOP) return
    val detail = transport.outputItemDone ?: return
    put("stream_stage", ModelStreamStage.OUTPUT_ITEM_STOP.name)
    transport.streamIssue?.let { put("stream_issue", it.name) }
    put("output_item_done", JSONObject().apply {
        put("kind", detail.kind.name)
        put("check", detail.check.name)
        detail.searchCheck?.let { put("search_check", it.name) }
        detail.missingCallField?.let { put("missing_call_field", it.name) }
        detail.missingFields?.let { put("missing_fields", it) }
        detail.extraFields?.let { put("extra_fields", it) }
    })
}
