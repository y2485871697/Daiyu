package app.daiyu.android.diagnostics

import app.daiyu.android.domain.ModelStreamIssue
import app.daiyu.android.domain.ModelTransportDiagnostic
import org.json.JSONObject

/** The retry log has a smaller per-row budget. Keep the same closed fields in all three logs. */
internal fun JSONObject.putItemIdentity(transport: ModelTransportDiagnostic) {
    if (transport.streamIssue != ModelStreamIssue.ITEM_IDENTITY) return
    val detail = transport.itemIdentity ?: return
    put("stream_stage", transport.streamStage?.name ?: "NONE")
    put("stream_issue", ModelStreamIssue.ITEM_IDENTITY.name)
    put("item_identity", JSONObject().apply {
        put("kind", detail.kind.name)
        put("reason", detail.reason.name)
        detail.outputIndex?.let { put("output_index", it) }
        detail.previousIndex?.let { put("previous_index", it) }
        detail.previousIndexDone?.let { put("previous_index_done", it) }
        put("via_alias", detail.viaAlias)
        put("id_length", detail.idLength)
        put("id_blank", detail.idBlank)
    })
}
