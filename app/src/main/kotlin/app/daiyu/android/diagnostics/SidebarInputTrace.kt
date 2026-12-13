package app.daiyu.android.diagnostics

internal const val SIDEBAR_INPUT_EVENT = "sidebar_input"

internal fun sidebarInputSample(surface: String, phase: String, vararg fields: Pair<String, Any?>) {
    if (!ChatGeometryTrace.active) return
    ChatGeometryTrace.sample(SIDEBAR_INPUT_EVENT, "surface" to surface, "phase" to phase, *fields)
}
