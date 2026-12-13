package app.daiyu.android.diagnostics

import org.json.JSONObject

/** Labels describe sampled app-side work, not its caller, total time or responsibility for jank. */
internal enum class AccessibilityJankEvidence(val label: String) {
    OTHER_ACCESSIBILITY("other_accessibility"), SEMANTICS_TREE("semantics_tree"),
    COMPOSE_SEMANTICS_UPDATE("compose_semantics_update"), SYSTEM_NODE_QUERY("system_node_query");

    companion object {
        private const val CONTROLLER = "android.view.AccessibilityInteractionController"
        private const val COMPOSE_DELEGATE = "androidx.compose.ui.platform.AndroidComposeViewAccessibilityDelegate"

        fun classify(stack: Array<StackTraceElement>): AccessibilityJankEvidence? {
            var best: AccessibilityJankEvidence? = null
            for (frame in stack) {
                val cls = frame.className
                val method = frame.methodName
                val candidate = when {
                    (cls == CONTROLLER || cls.startsWith("$CONTROLLER\$")) &&
                        (method.startsWith("findAccessibilityNodeInfo") || method.startsWith("prefetchAccessibilityNode") ||
                            method == "populateAccessibilityNodeInfoForView") -> return SYSTEM_NODE_QUERY
                    cls.startsWith(COMPOSE_DELEGATE) &&
                        (method.contains("checkForSemanticsChanges", ignoreCase = true) ||
                            method.contains("semanticsChangeChecker", ignoreCase = true) ||
                            method.startsWith("sendAccessibilitySemanticsStructureChangeEvents") ||
                            method.startsWith("updateSemanticsNodesCopyAndPanes") || method.startsWith("sendSemanticsPropertyChangeEvents")) -> COMPOSE_SEMANTICS_UPDATE
                    cls.startsWith("androidx.compose.ui.semantics.") -> SEMANTICS_TREE
                    cls.startsWith(COMPOSE_DELEGATE) || cls.startsWith("android.view.accessibility.") ||
                        cls == CONTROLLER || cls.startsWith("$CONTROLLER\$") -> OTHER_ACCESSIBILITY
                    else -> null
                }
                best = strongest(best, candidate)
            }
            return best
        }

        fun strongest(a: AccessibilityJankEvidence?, b: AccessibilityJankEvidence?): AccessibilityJankEvidence? =
            if ((a?.ordinal ?: -1) >= (b?.ordinal ?: -1)) a else b

        // The duplicate retained across frame-log rotation contains only fixed labels, times, and two state flags.
        fun retainedRow(row: JSONObject): JSONObject? {
            val evidence = entries.firstOrNull { it.label == row.optString("accessibility_evidence") } ?: return null
            val kind = row.optString("kind")
            if (kind != "main_slow_stack" && kind != "main_slow_message" && kind != "chat_scroll_stack") return null
            return JSONObject().put("kind", kind).put("accessibility_evidence", evidence.label).apply {
                for (key in listOf("seq", "start_ns", "at_ns", "end_ns")) {
                    val value = row.optLong(key, -1L)
                    if (value >= 0) put(key, value)
                }
                if (kind == "chat_scroll_stack") {
                    val phase = row.optString("phase")
                    if (phase == "drag" || phase == "scroll") put("phase", phase)
                    for (key in listOf("accessibility_enabled", "touch_exploration"))
                        if (row.opt(key) is Boolean) put(key, row.getBoolean(key))
                }
            }
        }
    }
}
