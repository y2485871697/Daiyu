# P09 concrete summary-model adapter (not Controller integration)

`ProviderSummaryModelResolver` implements the existing `SummaryModelResolver` seam.
Pass a lookup of **explicit summary registry entries**, keyed by the saved
`SummaryModelBinding`; a missing entry returns null, and a returned entry with a
mismatched provider/model identity throws. There is no main-model settings loader,
default model, retry, or fallback. Registry IDs are opaque: `apiModel` is the explicit
wire-name mapping and must exactly match the immutable `ProviderSnapshot.model`.
The host still owns credential authorization and obtaining the registry entry.

Every `SummaryProviderConfiguration` supplies a known context window, exact input
budget, wire output cap (or Codex local acceptance cap), additional reasoning reserve, provider/native-instruction
overhead, and request inactivity limit. The equality checked is:

```
inputBudgetTokens = contextWindowTokens - maxOutputTokens
                    - reasoningReserveTokens - providerOverheadTokens
```

The native instruction's conservative UTF-8-byte estimate must fit the supplied
overhead; the host must also reserve provider framing. These are local conservative
capacity estimates, not provider usage receipts or inferred model capabilities.
`ModelContextSummarizer` continues to count the complete encoded evidence/request
against that input budget. No new cut-selection/compression algorithm is introduced.

The independent `SummaryProviderFactory` uses the existing `ResponsesModel` and
`MessagesModel` constructors with copied settings, native `instructions`/`system`,
and fixed `max_output_tokens`/`max_tokens` for API Key providers. Codex OAuth uses the
same frozen login reference and per-POST credential resolver, with no second API Key;
its request omits the unsupported `max_output_tokens`. OAuth summaries enforce the
configured output limit locally: visible prose plus visible reasoning are conservatively
bounded in UTF-8 bytes, and reported total output tokens are checked when supplied.
Missing usage stays unknown; encrypted reasoning is not counted as visible prose.
Exceeding either limit cancels the request and rejects the whole summary, never truncates
it into an accepted result. This does not impose a server generation or billing cap;
the inactivity watchdog and final capacity checks remain in force.

The adapter always calls the explicit
empty-tool-definition overload. Provider tool flags do not authorize summary tools.
For the summary request only, custom-body options are restricted to scalar
`temperature`, `top_p`, and the protocol-validated `service_tier`. Model, output or
reasoning budgets, instructions, tool fields and unknown extensions are rejected,
not silently merged. Original provider settings are unchanged.

The concrete session is single-use. It rejects `ToolReady`, discards provisional
text/reasoning, and emits text only from the actual provider session's authoritative
`ProtocolOutput` **after** `next` successfully returns. Incomplete, failed, empty,
refusal-only and cancelled outputs cannot become a summary. Existing cancellation
registration reaches the real session/HTTPS connection.

The monotonic inactivity window starts at summarizer entry, including initial history planning,
and each independent chunk, merge or format-repair request has its own window. Opening the
provider or negotiating a rejected setting does not restart the clock. While streaming, growing
text or reasoning renews the window; heartbeats, usage, empty deltas and repeated snapshots do not.
The watchdog checks the most recent window before cancelling the provider session, so an active
stream can take longer than the configured interval (120 seconds for catalog models).

Preparation and final acceptance still reject an expired request even if the timer is delayed.
Disconnect is best-effort; provider/transport errors can still fail independently. Only a successful
terminal result can be published. A timeout does not replay the request or change the originals or
current archive. The same summary adapter applies to manual and automatic compression.

Offline JVM coverage is in `ProviderSummaryModelTest`: both real wire bodies,
configuration freezing, opaque/exact bindings and budgets, unsafe custom options,
no tools/no fallback, terminal-only output, provider/HTTP/network errors, no replay,
active cancellation, and independently fired inactivity deadlines. Deterministic clock
fixtures additionally cover preparation exhaustion without a connection or original
mutation, adapter preparation, remaining-time scheduling without reset at `next`,
late connections, late successful responses without a timer callback, final acceptance,
and nanoTime wraparound. Paced Chat Completions and Responses fixtures cover a stream
that runs past 120 seconds and one that stops progressing despite keepalives.


In a multi-shard operation, all shard and merge sessions share one progress deadline.
Independent admissions can run concurrently, and the merger consumes results in source
order. An explicit HTTP 429 before streaming can requeue only its rejected attempt,
with a fresh usage identity, provider cooldown and reduced concurrency. Unknown results
or stream failures are never replayed. Cancellation drains all workers before publication
or release of the parent reservation.

Release run `48100023411/1@b80482af4` passed source contracts, all 48 wire adapter
tests and 10 saved catalog resolution tests; three fixtures retained serial/shard-local
assumptions. The replacement fixtures cover the shared clock, drained cancellation,
ordered merge, and concurrent independent attempts. Full Release validation remains due.
