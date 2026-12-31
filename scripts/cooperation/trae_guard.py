"""Daiyu-only overlay. Fail closed on upstream retry-loop changes, before writing any files."""


def adapt(name, source):
    def change(before, after):
        nonlocal source
        if source.count(before) != 1:
            raise ValueError('review TRAE retry boundary: ' + name)
        source = source.replace(before, after)

    if name == 'TraeUpstream.kt':
        change('internal class Attempt(val sessionId: String)',
               'internal class Attempt(val sessionId: String, val retry: (String) -> Boolean)')
    elif name == 'TraeAgentV3Upstream.kt':
        change('                    saltRetried = true', '''                    if (attempt?.retry?.invoke("agent:4011") == false) { settle(usage, err); return }
                    saltRetried = true''')
    elif name == 'TraeAgentV5Upstream.kt':
        # A tool continuation is not a replay. Charge context rebuilds, busy retries,
        # salt rotation and empty/rejected-turn retries to the same bridge budget.
        change('        var emptyReasks = 0', '''        var emptyReasks = 0
        var replay: String? = null''')
        change('            val isResumeUser = !freshTranscript', '''            val retryReason = replay
            if (retryReason != null && (emittedChoices || attempt?.retry?.invoke(retryReason) == false)) {
                finishWithError(retryReason); return
            }
            replay = null
            val isResumeUser = !freshTranscript''')
        change('                val e = gen.err', '''                val e = gen.err
                if (emittedChoices) { finishWithError(e); return }
                replay = e''')
        change('                            val waitMs = if (busyRetries == 0) 2_000L else 4_000L\n', '')
        change('                            if (!cancellableSleep(cancel, waitMs)) continue', '                            continue')
        change('                            if (cancellableSleep(cancel, ThreadLocalRandom.current().nextLong(1_000L, 3_001L))) {\n                                settle(null, "cancelled"); return\n                            }\n', '')
        change('并短退避 1–3s', '并使用请求级退避')
        change('                            if (cancellableSleep(cancel, 1_000L)) { settle(null, "cancelled"); return }\n', '')
        change('                emptyReasks++', '''                replay = "agent:empty"
                emptyReasks++''')
        change('                    rebuiltReject = true', '''                    replay = "agent:tool_loop"
                    rebuiltReject = true''')
        change('                    rebuilds++\n                    S.resetContext()\n                    freshTranscript = true\n                    pendingImages = null\n                    rebuiltSuffixRule = retryRule(rejected)', '''                    replay = "agent:tool_loop"
                    rebuilds++
                    S.resetContext()
                    freshTranscript = true
                    pendingImages = null
                    rebuiltSuffixRule = retryRule(rejected)''')
        change('        Log.w(TAG, "v5 fail uid=${uid.take(8)} model=$model $msg")', '        // No account identifiers or upstream error text in logcat.')
    return source
