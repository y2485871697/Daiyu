package app.daiyu.android

/** An independent next draft. Null means the next editor has not been changed; empty is an edit.
 * Writers publish the value while holding the same SQLite write transaction used by acceptance. */
internal class ComposerSuccessorDraft {
    @Volatile var text: String? = null
        internal set
}
