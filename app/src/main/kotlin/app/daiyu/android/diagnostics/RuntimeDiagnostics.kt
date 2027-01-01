package app.daiyu.android.diagnostics

import app.daiyu.android.ReplyVideoLoad
import app.daiyu.android.attachments.AttachmentAttempt
import app.daiyu.android.ChatController.PreparationRevocation
import app.daiyu.android.ImageSendCancellationSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Fixed categories and numeric metadata only; never accepts a payload, URL or exception message. */
internal object RuntimeDiagnostics {
    enum class Stage { RUN, RUN_SLICE_FAILURE, MODEL_OPEN, MODEL_REQUEST, MODEL_EVENT, MODEL_ACK, TOOL_EXECUTION,
        CHECKPOINT_FREEZE, CHECKPOINT_ENCODE, CHECKPOINT_TRANSACTION, MESSAGE_WRITE, ARCHIVE_ENCODE, ARCHIVE_READ,
        ARCHIVE_TOOL_PAGE_READ, ARCHIVE_TOOL_COMPACTED_READ,
        SQL_TEXT_READ, SQL_TEXT_LARGE_READ, SQL_TEXT_PROOF, MESSAGE_DECODE, HISTORY_RECEIPT, APPS_QUERY, APPS_LABELS,
        CONTEXT_PREPARE, SEND_CONTEXT_CANCELLATION, VIDEO_FILES_CANCELLATION, CONTEXT_READ, CONTEXT_REVISION, CONTEXT_PREFLIGHT, CONTEXT_PRESSURE,
        ACTIVITY_CREATE, ACTIVITY_FIRST_DRAW, ACTIVITY_RESUME, ACTIVITY_STOP, ACTIVITY_DESTROY,
        CHAT_RESTORE, CHAT_PRESENTATION, CHAT_CONTEXT_RECEIPT, TOOL_RECEIPT_PROJECTION, COMPOSER_ATTACHMENT,
        SUMMARY_WAIT, SUMMARY_TOTAL, SUMMARY_SNAPSHOT, SUMMARY_SELECT, SUMMARY_SUMMARIZE, SUMMARY_PREPARE,
        SUMMARY_OPEN, SUMMARY_SESSION, SUMMARY_REQUEST, SUMMARY_REPAIR,
        SUMMARY_BATCH, SUMMARY_MERGE, SUMMARY_ARCHIVE, SUMMARY_COMMIT, SUMMARY_REDUCTION, CONVERSATION_DELETE,
        COMPOSER_ADMISSION, SUPPLEMENT_ADMISSION, SUPPLEMENT_DURABLE,
        GUI_CONNECTION, GUI_OBSERVE, GUI_CAPTURE, GUI_WINDOW_WITNESS, GUI_PLATFORM_CAPTURE, GUI_ENCODE, GUI_PIXEL_EXTRACT, GUI_VALIDATE,
        GUI_ACTION, GUI_GESTURE_SUBMIT, GUI_GESTURE_WAIT, UI_PREPARE, UI_DISPATCH, UI_PUBLISH, UI_OPERATION_FAILURE,
        SPEECH_SYNTHESIS, MIMO_PREVIEW, VOICE_SEARCH, DICTATION_STARTUP, REPLY_HAPTIC, REPLY_WAIT_PROJECTION, REPLY_WAIT_REVEAL,
        REPLY_WAIT_DRAW, REPLY_PARSE, REPLY_PARSE_QUEUE, PROMPT_CACHE_WIRE, REPLY_WAIT_REASONING, REPLY_WAIT_ADMISSION, RUN_CLEANUP,
        TERMINAL_JOB_STOP, IMAGE_SEND_ROUTE, IMAGE_SEND_PREPARE, VIDEO_SEND_PREPARE, MIXED_SEND_PREPARE,
        MEDIA_SEND_HISTORY_READ, MEDIA_SEND_HISTORY_APPLY, IMAGE_SEND_UI, ATTACHMENT_ENTRY, HISTORY_SEARCH_READ, HISTORY_SEARCH_JUMP, DIAGNOSTIC_PICKER_IME, SCREEN_PIPELINE, MEDIA_LOOKUP, APP_APK_DOWNLOAD, SCREEN_APK_DOWNLOAD,
        HISTORY_BATCH_CONTENT, HISTORY_BATCH_MARKDOWN, HISTORY_BATCH_LAYOUT, HISTORY_BATCH_MEDIA }
    enum class Code {
        APK_START, APK_PROGRESS, APK_PAUSE, APK_CLEAR, APK_VERIFY, APK_READY, APK_IO_ERROR, APK_REJECTED,
        HISTORY_PHYSICAL_UNITS, HISTORY_EFFECTIVE_UNITS, HISTORY_INDEX_UNITS, HISTORY_VERIFIED_BYTES,
        HISTORY_HEAP_RESERVE, HISTORY_HEAP_RECOVERED,
        MESSAGE_UNCHANGED, MESSAGE_BOUND_COLUMNS, BLOCKS_VERIFIED, PAYLOAD_RECYCLED,
        PAYLOAD_SAME_LENGTH, PAYLOAD_RESIZED, FRAGMENTS_RECYCLED, HISTORY_BOUND_VERIFIED, OVERSIZED_ROW_VERIFIED,
        LOOKUP_PROTOCOL, LOOKUP_TOOLS_OFF, LOOKUP_NATIVE_OFF, LOOKUP_NO_EVENT, LOOKUP_NO_COMPLETION, LOOKUP_NO_CITATION,
        LOOKUP_CONFIG, LOOKUP_TARGET, LOOKUP_DOCUMENT, LOOKUP_REQUEST, LOOKUP_RECEIPT, LOOKUP_SEARCH, LOOKUP_JSON,
        LOOKUP_SOURCE, LOOKUP_OPTIONS, LOOKUP_TIMEOUT, LOOKUP_CONTINUATION, LOOKUP_LIMIT,
        SCREEN_LAUNCH_REPLY_LOST, SCREEN_LAUNCH_PENDING, SCREEN_LAUNCH_ACCEPTED,
        SCREEN_RESTART_UNSUPPORTED, SCREEN_LAUNCH_REJECTED, SCREEN_LAUNCH_UNKNOWN,
        SCREEN_LAUNCHER_MISSING, SCREEN_LAUNCHER_AMBIGUOUS, SCREEN_LAUNCHER_INVALID,
        SCREEN_TREE, SCREEN_TREE_TRUNCATED, SCREEN_CAPTURE_READY, SCREEN_IMAGE_SELECTED,
        SCREEN_IMAGE_NOT_PENDING, SCREEN_IMAGE_NEWER_OBSERVATION, SCREEN_IMAGE_NON_RESULT_TAIL,
        SCREEN_IMAGE_UNMATCHED, SCREEN_IMAGE_READ_FAILED, SCREEN_IMAGE_PROJECTED,
        SCREEN_IMAGE_BODY_SENT, SCREEN_IMAGE_HTTP_OK, SCREEN_IMAGE_HTTP_REJECTED,
        FILE_IMAGE_SOURCE_FAILED, FILE_IMAGE_TOO_LARGE, FILE_IMAGE_CANCELLED, FILE_IMAGE_RECEIPT_FAILED,
        FILE_IMAGE_READY, FILE_IMAGE_UNMATCHED, FILE_IMAGE_NOT_PENDING, FILE_IMAGE_NON_RESULT_TAIL,
        FILE_IMAGE_SELECTED, FILE_IMAGE_ASSET_FAILED, FILE_IMAGE_ASSETS_READ, FILE_IMAGE_PROJECTED,
        FILE_IMAGE_WIRE_VERIFIED, FILE_IMAGE_WIRE_MISMATCH,
        FILE_IMAGE_BODY_SENT, FILE_IMAGE_HTTP_OK, FILE_IMAGE_HTTP_REJECTED,
        FILE_IMAGE_PENDING_COMPACTION, FILE_IMAGE_PENDING_COMPACTION_FAILED, FILE_IMAGE_PENDING_SESSION_REOPEN,
        PICKER_IME_SAVE_RETURN, PICKER_IME_HIDE_REQUEST, PICKER_IME_SAMPLE,
        UI_OP_GUARD_ACTIVITY, UI_OP_GUARD_DATA_BUSY, UI_OP_GUARD_ACTION,
        UI_OP_PANE_READ, UI_OP_PANE_PREPARE, UI_OP_PANE_PUBLISH,
        INPUT_TEXT_DELTA, INPUT_TEXT_FINAL, INPUT_REASON_DELTA, INPUT_REASON_FINAL, INPUT_OTHER,
        BODY_NO_SOURCE, BODY_WAIT_WORK, BODY_WAIT_REASON, BODY_WAIT_PARSE, BODY_NO_CURSOR, BODY_NO_PAINT,
        BODY_SOURCE_CHANGED, BODY_TAKEOVER, BODY_CAUGHT_UP, DETACHED_REASON, DETACHED_BODY,
        REPLY_CONTROL_PROJECTION, COMPRESSION_PROJECTION, COMPRESSION_TIMELINE_READ, CHILD_PREVIEW_LIFETIME, WORKFLOW_SURFACE_GEOMETRY, WORKFLOW_TOOL_STATUS_CHANGE, BACKGROUND_CURSOR, BACKGROUND_MOTOR_SUBMITTED,
        BACKGROUND_NOT_PACED, BACKGROUND_FOREGROUND, BACKGROUND_READ_REJECTED, BACKGROUND_WAIT, BACKGROUND_NO_PENDING,
        VIEWPORT_REPLY_INACTIVE, VIEWPORT_REPLY_PAUSED, VIEWPORT_REPLY_NO_PENDING, VIEWPORT_REPLY_WAITING_WORKFLOW,
        VIEWPORT_REPLY_WAITING_SOURCE, VIEWPORT_REPLY_ADVANCING, VIEWPORT_REPLY_CAUGHT_UP,
        BACKGROUND_HOST_REJECTED, BACKGROUND_RINGER_MODE, BACKGROUND_FILTER, BACKGROUND_PULSE_MS,
        INK_DRAW, INK_NO_LISTENER, DOCUMENT_DRAW, DETACHED_ADVANCE, TICK_OFFER,
        TICK_EXPIRED, TICK_FIRE, TICK_DISPOSED, INK_CALLBACK_BLOCKED, ROW_FORWARD, ROW_HIDDEN, TERMINAL_GATE,
        HOST_REJECT, HOST_FORWARD, BINDING_GONE, SESSION_CLOSED, NO_OWNER,
        NOT_VISIBLE, NOT_ALLOWED, THROTTLED, VISIBLE_HAPTIC_SUBMITTED, MOTOR_SYSTEM_DISABLED,
        MOTOR_UNAVAILABLE, MOTOR_PERMISSION_DENIED, MOTOR_FAILED,
        TOOL_CARD_ARRIVAL, TOOL_CARD_DRAW, TOOL_CARD_MOTOR, REASONING_COMPLETE_HAPTIC,
        TOOL_CARD_PAINT_ACCEPTED, TOOL_CARD_PAINT_REJECTED, TOOL_CARD_MOTOR_SKIPPED, TOOL_CARD_MOTOR_REJECTED,
        CLEANUP_GUI, CLEANUP_LIVE_MCP, CLEANUP_MCP, CLEANUP_CHILD_MODELS,
        CLEANUP_DEVICE, CLEANUP_PLATFORM_ACTION, CLEANUP_SHIZUKU, CLEANUP_TERMINAL,
        CLEANUP_TERMINAL_JOB, CLEANUP_BROWSER, CLEANUP_SKILL, CLEANUP_REFERENCE,
        ROOT_SCOPE_LAUNCHER_WAIT, ROOT_SCOPE_READER_WAIT, ROOT_SCOPE_PROTOCOL_INVALID,
        ROOT_SCOPE_DRAIN_ERROR, ROOT_SCOPE_RECEIPT_MISSING,
        CLEANUP_FIXED_COMMAND, CLEANUP_BACKGROUND, CLEANUP_GENERATION, CLEANUP_VIRTUAL_DISPLAY, VIRTUAL_CLEANUP_DETAIL,
        CLEANUP_ORDINARY, CLEANUP_WORKSPACE, CLEANUP_OTHER,
        TERMINAL_DRAIN_STOP_PENDING, TERMINAL_DRAIN_BUDGET_EXHAUSTED, TERMINAL_DRAIN_OWNER_PENDING,
        TERMINAL_DRAIN_DISPATCH_PENDING,
        TERMINAL_DRAIN_STARTUP_PENDING, TERMINAL_DRAIN_PROCESS_WAIT, TERMINAL_DRAIN_OUTPUT_WAIT,
        TERMINAL_DRAIN_HANDLE_MISSING, TERMINAL_DRAIN_OBSERVER_FAILED, TERMINAL_DRAIN_ANDROID_ROOT_WRAPPER_WAIT,
        TERMINAL_DRAIN_ANDROID_ROOT_LATE_EXIT,
        SU_DIGEST_MISSING, SU_DIGEST_DENIED, SU_DIGEST_UNAVAILABLE, SU_DIGEST_CHANGED, SU_RENEWAL_BUSY,
        LINUX_WORKSPACE_NOT_ADMITTED, LINUX_WORKSPACE_INSPECTION_FAILED,
        LINUX_WORKSPACE_TRANSPORT_CHANGED, LINUX_WORKSPACE_INSTALLATION_CHANGED,

        MIMO_CARD, MIMO_LIST, MIMO_EDIT_DURING_PREPARE, MIMO_HOST_STALE, MIMO_HOST_MATCH,
        MIMO_HTTP_MATCH, MIMO_HTTP_STALE, MIMO_MESSAGE_UNVERIFIED, MIMO_AUDIO_UNVERIFIED,
        MIMO_FIRST_START, MIMO_SAME_EDITOR, MIMO_CHANGED_REPEAT_AUDIO, MIMO_CHANGED_NEW_AUDIO, MIMO_LATE_START,
        MIMO_PLAYER_CLOSED, MIMO_RELEASE_FAILED, MIMO_SYNTHESIS_FAILED,
        SPEECH_REQUEST_INVALID, SPEECH_TRANSPORT_FAILED, SPEECH_HTTP_REJECTED, SPEECH_RESPONSE_TOO_LARGE,
        SPEECH_RESPONSE_EMPTY, SPEECH_AUDIO_REJECTED, SPEECH_AUDIO_SIZE_INVALID, SPEECH_AUTHORIZATION_DENIED,
        HISTORY_HIT_CLICK, HISTORY_HIT_CLICK_REJECTED, HISTORY_HIT_HOST_REJECTED, HISTORY_HIT_HOST_ACCEPTED,
        HISTORY_HIT_SELECT_BEGIN, HISTORY_HIT_RECENT_READY, HISTORY_HIT_INDEX_READY, HISTORY_HIT_PREPARED,
        HISTORY_HIT_OWNER_LOST, HISTORY_HIT_REVISION_RETRY, HISTORY_HIT_TIMELINE_RETRY, HISTORY_HIT_SELECT_FAILED,
        HISTORY_HIT_CANCELLED, HISTORY_HIT_PUBLISHED, HISTORY_HIT_VIEWPORT_GATE, HISTORY_HIT_TARGET_MISSING,
        HISTORY_HIT_TARGET_LIVE, HISTORY_HIT_TARGET_INDEXED, HISTORY_HIT_ARCHIVE_SEGMENT_MISSING,
        HISTORY_HIT_ARCHIVE_SEGMENT_FOUND, HISTORY_HIT_POSITIONED, HISTORY_HIT_DRAWN, HISTORY_HIT_DISMISSED,
        HISTORY_HIT_DRAW_RECEIPT_REJECTED, HISTORY_HIT_DISMISSED_MANUALLY,
        SEARCH_POLICY_FROZEN, SEARCH_POLICY_WIRE,
        SEARCH_WIRE_CHAT, SEARCH_WIRE_RESPONSES, SEARCH_WIRE_NONE, SEARCH_WIRE_RESUME,
        SEARCH_SEND_ATTEMPTED, SEARCH_SEND_COMPLETED, SEARCH_RUNNING, SEARCH_COMPLETED, SEARCH_FAILED,
        SEARCH_INCOMPLETE, SEARCH_NO_RECEIPT, SEARCH_RESPONSE_ENDED, SEARCH_RESPONSE_INTERRUPTED,
        COMMAND_COMPLETION_WAITING, COMMAND_COMPLETION_VERIFIED, COMMAND_COMPLETION_UNKNOWN,
        DELETE_TX_WAIT, DELETE_TX_ENTERED, DELETE_COMMIT_BEGIN, DELETE_COMMIT_RETURNED, DELETE_CLEANUP_FINISHED,
        DELETE_REQUESTED, DELETE_OWNER_BUSY, DELETE_GLOBAL_BUSY, DELETE_WORKER_STARTED, DELETE_WORKER_FAILED, DELETE_COMPLETED,
        DICTATION_TAP, DICTATION_REMOTE, DICTATION_OFFLINE, DICTATION_CONNECT_BEGIN, DICTATION_CONNECT_READY,
        DICTATION_MODEL_LOAD_BEGIN, DICTATION_MODEL_READY, DICTATION_MIC_READY, DICTATION_FIRST_PCM, DICTATION_FIRST_TEXT,
        BEGIN,
        CACHE_POLICY_NONE, CACHE_POLICY_5M, CACHE_POLICY_1H,
        CACHE_MARKERS_5M, CACHE_MARKERS_1H, CACHE_MARKERS_INVALID,
        CACHE_REQUEST_SENT, CACHE_HTTP_STATUS, CACHE_USAGE, CACHE_INPUT_TOKENS,
        CACHE_READ_TOKENS, CACHE_CREATION_TOKENS, CACHE_CREATION_5M_TOKENS, CACHE_CREATION_1H_TOKENS, CACHE_MESSAGE_STOP,
        CACHE_HIT,
        CACHE_MISS,
        CACHE_BYPASS,
        RECEIPT_ACCEPTED,
        RECEIPT_STALE,
        IMAGE_SEND_TAP, IMAGE_SEND_RECEIPT_DELIVERED, IMAGE_SEND_EDITOR_SETTLED, IMAGE_SEND_FENCE_RELEASED,
        IMAGE_SEND_ROW_PROJECTED, IMAGE_SEND_RUN_CONTROL_PROJECTED,
        REGEN_TAP, REGEN_CUT_COMMITTED, REGEN_PAUSE_REQUESTED, REGEN_STALE, REGEN_BUSY, REGEN_NO_TARGET,
        REGEN_ADMITTED, REGEN_ACCEPTED, REGEN_UNKNOWN, REGEN_REJECTED, REGEN_RECEIPT_STALE,
        REGEN_PROMPT_CREATED, REGEN_PROMPT_DISMISSED, REGEN_CONFIRM_CLICK, REGEN_CONFIRM_IGNORED,
        REGEN_CONFIRM_DISPATCH, REGEN_OWNER_INVALIDATED, REGEN_BINDING_REPLACED, REGEN_CURRENT_CHECK_FAILED,
        REGEN_PROMPT_BLOCKED, REGEN_OWNER_CHANGED, REGEN_SNAPSHOT_CHANGED, REGEN_REVISION_CHANGED,
        REGEN_WORKER_STARTED, REGEN_CUT_STARTED, REGEN_SEND_STARTED, REGEN_SEND_FAILED,
        REGEN_SEND_ACCEPTED, REGEN_NOT_SENT, REGEN_SEND_UNKNOWN, REGEN_WORKER_REJECTED, REGEN_WORKER_UNKNOWN,
        REGEN_PREVIEW_PUBLISHED, REGEN_NO_PREVIEW,
        SUPPLEMENT_QUEUED, SUPPLEMENT_UI_RECEIPT, SUPPLEMENT_EDITOR_SETTLED, SUPPLEMENT_COMMIT_ACCEPTED,
        SUPPLEMENT_COMMIT_REJECTED, SUPPLEMENT_COMMIT_UNCONFIRMED,
        SUMMARY_REDUCED, SUMMARY_NOT_REDUCED, SUMMARY_EMPTY,
        FIRST_EVENT,
        FIRST_TEXT,
        FIRST_REASONING,
        PROTOCOL_TERMINAL,
        SOURCE_CHUNKS,
        SUMMARY_INPUT_BUDGET, SUMMARY_SOURCE_CHARS, SUMMARY_CHUNK, SUMMARY_REPLAY_BUDGET,
        SUMMARY_LANE_ADMITTED, SUMMARY_LANE_REQUEUED, SUMMARY_OUTPUT_PROGRESS,
        CHAT_FIRST_DRAW_DEFERRED, // Historical trace code; no longer emitted.
        CHAT_DISPLAY_MEMORY_HIT,
        CHAT_HISTORY_RESUME, CHAT_HISTORY_DECISION, CHAT_HISTORY_READ, CHAT_HISTORY_APPLY, CHAT_HISTORY_STALE, CHAT_HISTORY_ERROR,
        COMMAND_PREVIOUS_OUTCOME_UNKNOWN,
        FORMAT_REPAIR,
        DEADLINE_EXPIRED,
        CANCEL_REQUESTED,
        TERMINAL_STOP_ADMISSION_REJECTED, TERMINAL_STOP_OWNER_REJECTED, TERMINAL_STOP_HANDLE_UNAVAILABLE,
        TERMINAL_STOP_IDENTITY_UNVERIFIED, TERMINAL_STOP_SIGNAL_FAILED, TERMINAL_STOP_REQUEST_PENDING,
        TERMINAL_STOP_ALREADY_EXITED, TERMINAL_STOP_SHELL_EXITED, TERMINAL_STOP_ROOT_SCOPE_EXITED,
        TERMINAL_STOP_DRAIN_CONFIRMED, TERMINAL_STOP_EXECUTION_UNKNOWN,
        GESTURE_SUBMITTED,
        GESTURE_CALLBACK,
        CAPTURE_AGE,
        INITIAL_WITNESS,
        FINAL_WITNESS,
        CAPTURE_CALLBACK,
        CAPTURE_CALLBACK_FAILED,
        VALIDATION_PIXELS_ONLY,
        END,
        FAILURE,
        OOM,
        STALL,
        DROPPED,
        REJECTED,
        UNKNOWN,
        FRAME_EQUAL,
        PIXELS_MISSING,
        DIMENSIONS_CHANGED,
        NOT_A_TAP,
        DISPLAY_CHANGED,
        TARGET_OUTSIDE,
        REGION_TOO_SMALL,
        LOCAL_PIXELS_CHANGED,
        BLANK_TARGET,
        LOCAL_EQUAL,
        FRAME_CHANGED,
        ACTION_DELIVERY_UNCONFIRMED,
        ACTION_RESULT_REVOKED_UNCONFIRMED,
        ACTIVE_WINDOW_UNAVAILABLE_NOT_EXECUTED,
        APPLICATION_LAUNCH_PERMISSION_DENIED_NOT_EXECUTED,
        APPLICATION_LAUNCH_UNCONFIRMED,
        APPLICATION_NOT_LAUNCHABLE_NOT_EXECUTED,
        APPLICATION_PACKAGE_UNAVAILABLE_NOT_EXECUTED,
        APPLICATION_RESOLUTION_FAILED_NOT_EXECUTED,
        APPLICATION_TARGET_MISMATCH_NOT_EXECUTED,
        APPLICATION_WINDOW_AMBIGUOUS_NOT_EXECUTED,
        APPLICATION_WINDOW_DISPLAY_MISMATCH_NOT_EXECUTED,
        APPLICATION_WINDOW_ID_MISMATCH_NOT_EXECUTED,
        APPLICATION_WINDOW_LIMIT_EXCEEDED_NOT_EXECUTED,
        APPLICATION_WINDOW_METADATA_UNAVAILABLE_NOT_EXECUTED,
        APPLICATION_WINDOW_NOT_ACTIVE_NOT_EXECUTED,
        APPLICATION_WINDOW_REQUIRED_NOT_EXECUTED,
        APPLICATION_WINDOW_ROOT_UNAVAILABLE_NOT_EXECUTED,
        CANCELLED_NOT_EXECUTED,
        CAPTURE_CONTENT_CHANGED_NOT_EXECUTED,
        CAPTURE_GEOMETRY_CHANGED_NOT_EXECUTED,
        CAPTURE_ID_MISMATCH_NOT_EXECUTED,
        CAPTURE_STALE_NOT_EXECUTED,
        CAPTURE_WINDOW_CHANGED_NOT_EXECUTED,
        CONFIRMATION_ABORTED_BEFORE_TRANSFER_NOT_EXECUTED,
        CONFIRMATION_CANCELLED_OR_SERVICE_LOST_NOT_EXECUTED,
        CONFIRMATION_CLOSED_NOT_EXECUTED,
        CONFIRMATION_EXPIRED_NOT_EXECUTED,
        CONFIRMATION_TRANSFER_REJECTED_NOT_EXECUTED,
        CONFIRMATION_TRANSFER_UNCONFIRMED,
        FINAL_OBSERVATION_UNAVAILABLE_NOT_EXECUTED,
        FOREGROUND_DRAIN_PENDING_NOT_EXECUTED,
        GESTURE_CANCELLED_UNCONFIRMED,
        GESTURE_DELIVERY_UNCONFIRMED,
        GESTURE_IN_PROGRESS_NOT_EXECUTED,
        GESTURE_OUTSIDE_OBSERVED_WINDOW_NOT_EXECUTED,
        GESTURE_RESULT_UNCONFIRMED,
        GESTURE_TREE_CHANGED_OR_INCOMPLETE_NOT_EXECUTED,
        GESTURE_TREE_UNVERIFIABLE_NOT_EXECUTED,
        GESTURE_WINDOWS_UNVERIFIABLE_NOT_EXECUTED,
        GESTURE_WINDOW_OCCLUDED_NOT_EXECUTED,
        GESTURE_WINDOW_OCCLUDED_OR_OUTSIDE_NOT_EXECUTED,
        GUI_OPERATION_UNCONFIRMED,
        GUI_PREVIOUS_OPERATION_UNCONFIRMED,
        IME_SUBMIT_NOT_SUPPORTED_BY_FOCUSED_NODE_NOT_EXECUTED,
        IME_SUBMIT_UNSUPPORTED_API_NOT_EXECUTED,
        INVALID_TARGET_PACKAGE_NOT_EXECUTED,
        NODE_UNAVAILABLE_NOT_EXECUTED,
        OVERLAY_UNAVAILABLE_NOT_EXECUTED,
        PLATFORM_ACTION_ACCEPTED_NOT_VERIFIED,
        PLATFORM_GESTURE_ACCEPTED_NOT_VERIFIED,
        PLATFORM_GESTURE_COMPLETED_NOT_VERIFIED,
        PLATFORM_LAUNCH_ACCEPTED_NOT_VERIFIED,
        SCREENSHOT_DELIVERY_UNCONFIRMED,
        SCREEN_LOCKED_NOT_EXECUTED,
        SELF_APP_GLOBAL_ACTION_NOT_ALLOWED_NOT_EXECUTED,
        SELF_APP_TARGET_REQUIRED_NOT_EXECUTED,
        SELF_APP_VISUAL_FALLBACK_NOT_EXECUTED,
        GUI_BIND_CALLBACK, GUI_CONNECTED, GUI_OBSERVER_INIT_FAILED, GUI_RECEIVER_INIT_FAILED,
        GUI_SETTINGS_NOT_LISTED, GUI_SETTINGS_QUERY_FAILED, GUI_CHECK_NOT_LISTED, GUI_CHECK_QUERY_FAILED,
        GUI_INTERRUPTED, GUI_UNBOUND, GUI_DESTROYED, GUI_STATUS_REFRESH,
        SERVICE_DISCONNECTED_NOT_EXECUTED,
        SERVICE_PERMISSION_REVOKED_NOT_EXECUTED,
        SYSTEM_WINDOW_NODE_ACTIONS_ONLY_NOT_EXECUTED,
        TARGET_CHANGED_NOT_EXECUTED,
        TARGET_NOT_UNIQUE_RECONFIRM_NOT_EXECUTED,
        TARGET_PACKAGE_MISMATCH_NOT_EXECUTED,
        TARGET_TREE_TRUNCATED_RECONFIRM_NOT_EXECUTED,
        TARGET_UNAVAILABLE_RECONFIRM_NOT_EXECUTED,
        TARGET_UNSAFE_NOT_EXECUTED,
        TARGET_WINDOW_CHANGED_RECONFIRM_NOT_EXECUTED,
        VISUAL_CAPTURE_COORDINATES_OR_BACK_ONLY_NOT_EXECUTED,
        VISUAL_CAPTURE_UNAVAILABLE_NOT_EXECUTED,
        VISUAL_WINDOW_UNVERIFIABLE_NOT_EXECUTED,
        CANCELLED_BEFORE_GUI_EXECUTION,
        CONFIRMATION_ALREADY_OPEN,
        EXACT_ACTION_NOT_AUTHORIZED,
        FOREGROUND_BUSY,
        GUI_ACTION_PARAMETERS_REQUIRED,
        GUI_AUTHORIZATION_REVOKED,
        GUI_GESTURE_REQUIRES_OBSERVED_COORDINATES,
        GUI_HOST_UNAVAILABLE,
        GUI_LEASE_REVOKED_SERVICE_OR_OWNER_LOST,
        GUI_RUN_OWNER_MISMATCH,
        GUI_TARGET_CLARIFICATION_REQUIRED,
        GUI_WORKER_REQUIRED,
        NODE_NOT_IN_OBSERVATION,
        NODE_STALE,
        NO_ACTIVE_EXTERNAL_WINDOW,
        OBSERVATION_EXPIRED,
        OBSERVATION_ID_MISMATCH,
        OBSERVATION_NOT_AUTHORIZED,
        OBSERVATION_REQUIRED,
        OBSERVATION_STALE,
        OBSERVATION_UNAVAILABLE,
        PASSWORD_NODE_REFUSED,
        PLATFORM_ACTION_REJECTED,
        PLATFORM_GESTURE_REJECTED,
        SCREENSHOT_CANCELLED,
        SCREENSHOT_DIMENSIONS_EXCEED_LIMIT,
        SCREENSHOT_ENCODING_UNAVAILABLE,
        SCREENSHOT_NOT_EXPLICITLY_AUTHORIZED,
        SCREENSHOT_RESULT_REVOKED,
        SCREENSHOT_RESULT_UNAVAILABLE,
        SCREENSHOT_TREE_CHANGED,
        SCREENSHOT_TREE_UNVERIFIABLE,
        SCREENSHOT_UNAVAILABLE,
        SCREENSHOT_UNSUPPORTED_API,
        SCREENSHOT_WINDOW_CHANGED,
        SELF_APP_TARGET_LOST,
        SYSTEM_SETTINGS_UNAVAILABLE,
        TARGET_IDENTITY_EXCEEDS_BOUND,
        USER_MUST_ENABLE_SERVICE_IN_SYSTEM_SETTINGS,
    }
    private val processStartedNs = System.nanoTime()
    // Plain JVM hosts have an Android stub; missing identity must not discard the event.
    private val processId = try { android.os.Process.myPid() } catch (_: RuntimeException) { -1 }
    private val sequence = AtomicLong()
    private val dropped = AtomicLong()
    private val childDropped = AtomicLong()
    private val generation = AtomicLong()
    // Clear-only epoch: broad opt-in toggles must not invalidate automatic back/content evidence.
    private val backGeneration = AtomicLong()
    internal fun backEpoch(): Long = backGeneration.get()

    internal fun backIncident(incident: BackPerformanceRecorder.Incident) = automaticIncident(incident)

    internal fun popupIncident(incident: BackPerformanceRecorder.Incident, opened: Long,
        scroll: BackPerformanceRecorder.Scroll) = automaticIncident(incident, opened, scroll)

    private fun automaticIncident(incident: BackPerformanceRecorder.Incident, popupOpened: Long? = null,
        scrollAtOpen: BackPerformanceRecorder.Scroll? = null) {
        if (directory == null || incident.epoch != backGeneration.get()) return
        try {
            executor.execute {
                try {
                    if (incident.epoch != backGeneration.get()) return@execute
                    // Serialization and file locking happen ONLY on the existing bounded writer.
                    val value = JSONObject().put("stage", if (popupOpened == null) "BACK_PERFORMANCE" else "POPUP_PERFORMANCE").put("code", "INCIDENT")
                        .put("time_ms", System.currentTimeMillis()).put("kind", incident.kind.name)
                        .put("end_reason", incident.reason.name).put("commit_attempted", incident.commitAttempted)
                        .put("route_changed", incident.routeChanged).put("elapsed_ns", incident.elapsed)
                        .put("frame_count", incident.frames).put("slow_count", incident.slow).put("max_ns", incident.max)
                        .put("min_budget_ns", incident.minBudget).put("max_budget_ns", incident.maxBudget)
                        .put("min_refresh_hz", incident.minHz).put("max_refresh_hz", incident.maxHz)
                        .put("start_overlap_count", incident.overlapFrames).put("start_overlap_slow_count", incident.overlapSlow)
                        .put("phase_semantics", "INCLUSIVE_NOT_ADDITIVE")
                        .put("timeline_dropped", incident.timelineDropped).put("capture_timings_dropped", incident.capturesDropped)
                        .put("timeline", JSONArray().apply { incident.timeline.forEach { mark ->
                            put(JSONObject().put("event", mark.event.name).put("offset_ns", mark.offset).put("count", mark.count))
                        } })
                        .put("handoff_offsets_ns", JSONObject().apply {
                            incident.handoffOffsets.forEach { (event, offset) -> put(event.name, offset) }
                        })
                        .put("compose_observed", incident.composeObserved).put("compose_limited", incident.composeLimited)
                        .put("compose_timing_semantics", "NESTED_ELAPSED_NOT_CPU")
                        .put("compositions", JSONArray().apply { incident.compositions.forEach { sample ->
                            put(JSONObject().put("function", sample.function).put("start_offset_ns", sample.offset)
                                .put("inclusive_ns", sample.inclusive).put("self_ns", sample.self))
                        } })
                        .put("capture_timing_semantics", "ELAPSED_INCLUDING_SUSPENSION_NOT_CPU")
                        .put("capture_timings", JSONArray().apply { incident.captures.forEach { timing ->
                            put(JSONObject().put("phase", timing.phase.name).put("start_offset_ns", timing.offset)
                                .put("elapsed_ns", timing.duration).put("result", timing.result.name))
                        } })
                        .put("phases", JSONArray().apply { incident.phases.forEach { phase ->
                            put(JSONObject().put("phase", phase.phase.name).put("count", phase.count)
                                .put("inclusive_total_ns", phase.total).put("max_ns", phase.max)
                                .put("in_flight_count", phase.inFlight).put("in_flight_max_observed_ns", phase.inFlightMaxObserved))
                        } })
                        .put("worst_frames", JSONArray().apply { incident.worst.forEach { frame ->
                            put(JSONObject().put("total_ns", frame.duration).put("budget_ns", frame.budget)
                                .put("refresh_hz", frame.refreshHz).put("stages_ns", JSONArray(frame.stages))
                                .put("overlaps_start_unattributed", frame.overlapsStart).put("vsync_offset_ns", frame.vsyncOffset).apply {
                                    if (popupOpened != null) {
                                        put("source_window", frame.source?.name)
                                        put("scroll", frame.scroll?.name)
                                    }
                                })
                        } })
                    incident.startOverlap?.let { frame ->
                        value.put("nearest_start_overlap_unattributed", JSONObject()
                            .put("vsync_offset_ns", frame.vsyncOffset).put("total_ns", frame.duration)
                            .put("budget_ns", frame.budget).put("stages_ns", JSONArray(frame.stages)))
                    }
                    if (popupOpened != null) value.put("opened_ns", popupOpened)
                        .put("sampling_start", "WINDOW_REGISTERED").put("scroll_at_open", scrollAtOpen?.name)
                    val row = value.toString()
                    lock.withLock {
                        if (incident.epoch != backGeneration.get()) return@withLock
                        val missing = dropped.getAndSet(0)
                        if (missing > 0) append(JSONObject().put("code", Code.DROPPED.name).put("count", missing).toString())
                        append(row)
                        // A busy chat can rotate all three trace segments before a missing animation is reported.
                        // append already enforces 16 KiB including newline; eight rows fit the retained file cap.
                        if (popupOpened == null && (incident.kind == BackPerformanceRecorder.Kind.CUSTOM_SWIPE ||
                            incident.kind == BackPerformanceRecorder.Kind.PREDICTIVE)) appendRetainedRow(BACK_GESTURES, row)
                    }
                } catch (_: Throwable) { dropped.incrementAndGet() }
            }
        } catch (_: Throwable) { dropped.incrementAndGet() }
    }

    internal fun popupRequest(type: PopupPerformanceCapture.Type,
        requestEpoch: Long = backEpoch(), at: Long = System.nanoTime()) {
        if (directory == null || requestEpoch != backGeneration.get()) return
        try {
            executor.execute {
                try {
                    val row = JSONObject().put("stage", "POPUP_PERFORMANCE").put("code", "OPEN_REQUEST")
                        .put("time_ms", System.currentTimeMillis()).put("kind", type.name)
                        .put("event_ns", at).toString()
                    lock.withLock {
                        if (requestEpoch == backGeneration.get()) append(row)
                    }
                } catch (_: Throwable) { dropped.incrementAndGet() }
            }
        } catch (_: Throwable) { dropped.incrementAndGet() }
    }

    internal fun popupBoundary(boundary: PopupPerformanceCapture.Boundary) {
        if (directory == null || boundary.epoch != backGeneration.get()) return
        try {
            executor.execute {
                try {
                    val row = JSONObject().put("stage", "POPUP_PERFORMANCE")
                        .put("code", if (boundary.closed) "CLOSE" else "OPEN")
                        .put("time_ms", System.currentTimeMillis()).put("kind", boundary.type.name)
                        .put("opened_ns", boundary.opened).put("event_ns", boundary.at)
                        .put("sampling_start", "WINDOW_REGISTERED").put("scroll_at_open", boundary.scrollAtOpen.name)
                        .toString()
                    lock.withLock {
                        if (boundary.epoch == backGeneration.get()) append(row)
                    }
                } catch (_: Throwable) { dropped.incrementAndGet() }
            }
        } catch (_: Throwable) { dropped.incrementAndGet() }
    }

    internal fun chatRecovery(incident: ChatRecoveryRecorder.Incident) {
        if (directory == null || incident.epoch != backGeneration.get()) return
        try {
            executor.execute {
                try {
                    if (incident.epoch != backGeneration.get()) return@execute
                    val row = JSONObject().put("stage", "CHAT_RECOVERY").put("code", "INCIDENT")
                        .put("time_ms", System.currentTimeMillis()).put("serial", incident.serial)
                        .put("elapsed_ns", incident.elapsed).put("end", incident.end.name)
                        .put("semantics", "NATIVE_DRAW_LAYOUT_NOT_PRESENTATION")
                        .put("before", incident.before?.json() ?: JSONObject.NULL)
                        .put("frames", JSONArray().apply { incident.frames.forEach { frame ->
                            put(frame.geometry.json().put("offset_ns", frame.offset))
                        } }).toString()
                    lock.withLock {
                        if (incident.epoch != backGeneration.get()) return@withLock
                        appendRetainedRow(CHAT_RECOVERY, row)
                        val missing = dropped.getAndSet(0)
                        if (missing > 0) append(JSONObject().put("code", Code.DROPPED.name).put("count", missing).toString())
                        append(row)
                    }
                } catch (_: Throwable) { dropped.incrementAndGet() }
            }
        } catch (_: Throwable) { dropped.incrementAndGet() }
    }

    internal val frameWorkHistory = FrameWorkHistory()
    private val active = ConcurrentHashMap<Long, Span>()
    private val modelStreamProgress = ModelStreamProgress()
    private val replyBodyDrawTrace = ReplyBodyDrawTrace()
    // Keep these rare transitions independent of the shared writer queue and the 256-row export.
    private data class RegenerationEvent(val time: Long, val code: Code)
    private val regenerationEvents = java.util.ArrayDeque<RegenerationEvent>()
    private const val REGENERATION_LIMIT = 96
    private const val MESSAGE_DELETE_LIMIT = 128
    private val messageDeletes = java.util.ArrayDeque<Pair<Long, DeleteStep>>()
    private val lock = ReentrantLock()
    @Volatile private var directory: File? = null
    @Volatile internal var checkpointPressure: CheckpointPressure? = null
        private set
    @Volatile var enabled = false
        set(value) = lock.withLock {
            if (field != value) {
                generation.incrementAndGet()
                checkpointPressure = if (value) CheckpointPressure() else null
                active.clear()
                modelStreamProgress.setEnabled(value)
                replyBodyDrawTrace.setEnabled(value)
                DmrRecorder.reset(directory, processStartedNs, generation.get(), value)
                HeapPeaks.reset(directory, generation.get(), processStartedNs, value)
                field = value
            }
        }
    private var reserve: ByteArray? = null
    private val executor by lazy { ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue(128),
        { work -> Thread(work, "daiyu-runtime-diagnostics").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()).apply { allowCoreThreadTimeOut(true) } }

    fun install(root: File) = lock.withLock {
        if (directory != null) return@withLock
        directory = root
        if (enabled) DmrRecorder.reset(root, processStartedNs, generation.get(), true)
        if (enabled) HeapPeaks.reset(root, generation.get(), processStartedNs, true)
        reserve = ByteArray(64 * 1024)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous != null) Thread.setDefaultUncaughtExceptionHandler { thread, failure ->
            try { fatal(failure, thread) } finally { previous.uncaughtException(thread, failure) }
        }
        Executors.newSingleThreadScheduledExecutor { work -> Thread(work, "daiyu-runtime-watchdog").apply { isDaemon = true } }
            .scheduleWithFixedDelay({
                try { checkStalls() } catch (_: Throwable) { }
                try {
                    val gc = try { android.os.Debug.getRuntimeStat("art.gc.blocking-gc-count")?.toLongOrNull() }
                        catch (_: RuntimeException) { null }
                    app.daiyu.android.memory.Dmr.heartbeat(gc ?: -1L)
                    DmrRecorder.checkpoint()
                } catch (_: Throwable) { /* Optional accounting must not stop the watchdog. */ }
            }, 5, 5, TimeUnit.SECONDS)
    }

    enum class ImageSendMilestone {
        ADMISSION_END, SETTINGS_END, ATTACHMENTS_READY, CONTEXT_READY, MODEL_READY,
        RESOURCES_READY, ACCEPTANCE_START, HISTORY_VERIFY_START, HISTORY_VERIFY_END,
        COMMITTED, RECEIPT_READY, RUN_INSTALL_END,
    }

    internal enum class ImageAcceptanceBlock {
        MODEL_BINDING_MISSING, PROVIDER_SLOT_CHANGED, MODEL_IDENTITY_CHANGED, PROVIDER_CONFIGURATION_STALE,
        PROVIDER_CHECK_FAILED, CHILD_CONFIGURATION_STALE, TERMINAL_CONFIGURATION_STALE,
        PREPARATION_REPLACED, CONTROLLER_CLOSED, PREPARATION_REVOKED, ALREADY_COMMITTING,
        AUXILIARY_CONFIGURATION_STALE, TOKEN_CANCELLED, AUTHORIZATION_REVOKED, IMAGE_HANDLE_REFUSED,
    }

    // One bounded row per attempt; the busy runtime ring may rotate before it is read.
    class ImageSendTimings internal constructor(private val startedNs: Long) {
        private val reachedMs = LongArray(ImageSendMilestone.entries.size) { -1 }
        internal var acceptanceBlock: ImageAcceptanceBlock? = null
            private set
        private var revocation: PreparationRevocation? = null
        private var imageSource: ImageSendCancellationSource? = null

        // The controller captures fixed enums at the failing check. Serialize outside its monitor.
        internal fun blocked(reason: ImageAcceptanceBlock, revocation: PreparationRevocation? = null,
            imageSource: ImageSendCancellationSource? = null) {
            if (acceptanceBlock != null) return
            acceptanceBlock = reason
            this.revocation = revocation
            this.imageSource = imageSource
        }

        internal fun rejectionJson(): JSONObject? = acceptanceBlock?.let { reason ->
            JSONObject().put("reason", reason.name).apply {
                revocation?.let { put("revocation", it.name) }
                imageSource?.let { put("image_source", it.name) }
            }
        }

        fun reached(milestone: ImageSendMilestone) {
            reachedMs[milestone.ordinal] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
        }

        internal fun json() = JSONObject().apply {
            ImageSendMilestone.entries.forEach { milestone ->
                val elapsed = reachedMs[milestone.ordinal]
                if (elapsed >= 0) put(milestone.name, elapsed)
            }
        }
    }

    class Span internal constructor(val stage: Stage, val id: Long, val revision: Long, val size: Long) {
        internal val epoch = generation.get()
        internal val started = System.nanoTime()
        internal val thread = Thread.currentThread()
        private val frameInterval = if (id == 0L) null else frameWorkHistory.start(epoch, started, stage, size, revision)
        internal var lastStall = started
        private val ended = java.util.concurrent.atomic.AtomicBoolean()
        fun end(failure: Throwable? = null, imageSendTimings: ImageSendTimings? = null) {
            try {
            if (id == 0L || epoch != generation.get()) return
            if (!ended.compareAndSet(false, true)) return
            frameInterval?.end = System.nanoTime()
            active.remove(id)
            if (failure is OutOfMemoryError) reserve = null
            val code = when {
                failure is OutOfMemoryError -> Code.OOM
                failure != null -> Code.FAILURE
                imageSendTimings?.acceptanceBlock != null -> Code.REJECTED
                else -> Code.END
            }
            if (code == Code.END) SidebarWorkCounters.completed(stage, size)
            emit(stage, code, id, elapsed(), revision, size, failure, thread,
                critical = failure != null || code == Code.REJECTED, sourceEpoch = epoch, imageSendTimings = imageSendTimings, spanEnded = true)
            } catch (_: Throwable) { }
        }
        fun mark(code: Code, size: Long = -1, count: Long = -1) {
            if (id == 0L || epoch != generation.get() || ended.get()) return
            emit(stage, code, id, elapsed(), count, size, sourceEpoch = epoch)
        }
        internal fun elapsed() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
    }

    private val noop = Span(Stage.RUN, 0, -1, -1)

    fun begin(stage: Stage, revision: Long = -1, size: Long = -1): Span {
        try {
            if (directory == null || !enabled) return noop
            val entryEpoch = generation.get()
            if (!lock.tryLock()) {
                dropped.incrementAndGet()
                HeapPeaks.current?.takeIf { it.epoch == entryEpoch }?.runtime(stage, Code.DROPPED, 0, size, revision)
                return noop
            }
            val span = try {
                if (!enabled || entryEpoch != generation.get()) return noop
                if (active.size >= 128) {
                    HeapPeaks.current?.runtime(stage, Code.DROPPED, 0, size, revision)
                    return noop
                }
                Span(stage, sequence.incrementAndGet(), revision, size).also { active[it.id] = it }
            } finally { lock.unlock() }
            emit(stage, Code.BEGIN, span.id, 0, revision, size, sourceEpoch = span.epoch)
            return span
        } catch (_: Throwable) { return noop }
    }

    inline fun <T> measure(stage: Stage, revision: Long = -1, size: Long = -1, work: () -> T): T {
        val timing = if (stage == Stage.SQL_TEXT_LARGE_READ && revision == 3L && size >= 0) TextSendTiming.current() else null
        val startedNs = if (timing == null) 0L else System.nanoTime()
        val span = begin(stage, revision, size)
        var failure: Throwable? = null
        try { return work() }
        catch (caught: Throwable) { failure = caught; throw caught }
        finally {
            try { timing?.largeHistory(size, System.nanoTime() - startedNs) } catch (_: Throwable) { }
            try { span.end(failure) } catch (_: Throwable) { }
        }
    }

    inline fun <T> measureImageSendPreparation(revision: Long, size: Long, work: (ImageSendTimings?) -> T): T {
        val span = begin(Stage.IMAGE_SEND_PREPARE, revision, size)
        val timings = if (span.id == 0L) null else ImageSendTimings(span.started)
        var failure: Throwable? = null
        try { return work(timings) }
        catch (caught: Throwable) { failure = caught; throw caught }
        finally { span.end(failure, timings) }
    }

    /** One END row only for work at or over [thresholdMs]; frequent fast work no longer evicts the ring. */
    fun slow(stage: Stage, startedNs: Long, thresholdMs: Long) {
        try {
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
            if (elapsed >= thresholdMs) emit(stage, Code.END, 0, elapsed, -1, -1)
        } catch (_: Throwable) { }
    }

    internal fun currentEpoch(): Long = generation.get()

    fun event(stage: Stage, code: Code, size: Long = -1, count: Long = -1,
        sourceEpoch: Long = generation.get()) =
        emit(stage, code, 0, 0, count, size, critical = code == Code.REJECTED || code == Code.UNKNOWN,
            sourceEpoch = sourceEpoch)

    // Per call, not per thread: concurrent archive requests must not share progress.
    enum class ArchiveStep {
        TRANSACTION, SESSION_OWNER, ARGUMENTS, AUTHORIZATION, DIRECTORY, OWNER_LOOKUP,
        NOT_PUBLISHED, LIVE_RUN, LIVE_CHECKPOINT, LIVE_VERIFY, LIVE_READ,
        ARCHIVE_METADATA, HISTORY_READ, PREFIX_VERIFY, BLOB_READ, BLOB_VERIFY,
        PAGE_SLICE, INDEX, FRAGMENT_CURSOR, ENCODE
    }

    class ArchiveTrace {
        val epoch = currentEpoch()
        val started = System.nanoTime()
        var step = ArchiveStep.TRANSACTION
    }

    // Never pass the throwable to emit: archive records contain no messages, frames or IDs.
    internal fun archiveToolFailure(toolName: String, failure: Throwable, trace: ArchiveTrace = ArchiveTrace()) {
        if (!enabled || trace.epoch != currentEpoch()) return
        try {
            val stage = when (toolName) {
                "context_archive_page" -> Stage.ARCHIVE_TOOL_PAGE_READ
                "read_compacted_history" -> Stage.ARCHIVE_TOOL_COMPACTED_READ
                else -> return
            }
            val code = when {
                archiveOutOfMemory(failure) -> { reserve = null; Code.OOM }
                failure is IllegalArgumentException || failure is SecurityException -> Code.REJECTED
                else -> Code.FAILURE
            }
            emit(stage, code, sequence.incrementAndGet(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - trace.started),
                -1, -1, critical = true, sourceEpoch = trace.epoch, archiveStep = trace.step)
        } catch (_: Throwable) { /* Best effort, including when the heap is exhausted. */ }
    }

    private fun archiveOutOfMemory(failure: Throwable): Boolean {
        var cause = failure
        repeat(8) { // Bounded even for cyclic cause chains.
            if (cause is OutOfMemoryError) return true
            cause = cause.cause ?: return false
        }
        return false
    }

    // Ordinary diagnostics remain categorical. The separate evidence file is local-only,
    // failure-only, credential-redacted and bounded; it never contains request headers or prompts.
    internal fun mediaLookupFailed(code: Code, epoch: Long, startedNs: Long, failure: Exception,
        protocol: app.daiyu.android.model.ProviderProtocol, evidence: app.daiyu.android.model.LookupSearchTrace?,
        rawEvidence: JSONObject? = null) {
        emit(Stage.MEDIA_LOOKUP, code, 0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs),
            -1, -1, failure, sourceEpoch = epoch, critical = true, lookupProtocol = protocol, lookup = evidence)
        if (rawEvidence != null) retainMediaLookupEvidence(epoch, rawEvidence)
    }

    private fun retainMediaLookupEvidence(epoch: Long, evidence: JSONObject) {
        if (!enabled || directory == null || epoch != generation.get()) return
        try {
            val row = JSONObject(evidence.toString()).put("code", "RAW_FAILURE_EVIDENCE")
                .put("time_ms", System.currentTimeMillis()).toString()
            if (row.toByteArray(Charsets.UTF_8).size > MEDIA_LOOKUP_EVIDENCE_ROW_BYTES) return
            executor.execute {
                try { lock.withLock {
                    if (enabled && epoch == generation.get()) appendRetainedRow(MEDIA_LOOKUP_EVIDENCE, row, limit = 2)
                } } catch (_: Throwable) { dropped.incrementAndGet() }
            }
        } catch (_: Throwable) { dropped.incrementAndGet() }
    }

    // Only bounded metrics and categorical reasons; no display, call, user or asset identifiers.
    internal enum class CleanupStep { SKIPPED, OK, LEASE_REQUIRED, REJECTED, TIMEOUT, UNREACHABLE, IO, RESPONSE }
    internal data class VirtualCleanup(val prepare: CleanupStep, val release: CleanupStep, val close: CleanupStep,
        val releaseHttp: Int, val deleteHttp: Int, val lastResponseAgeMs: Long) {
        fun json() = JSONObject().put("prepare", prepare.name).put("release_control", release.name)
            .put("backend_close", close.name).put("release_http", releaseHttp.takeIf { it in 100..599 } ?: -1)
            .put("delete_http", deleteHttp.takeIf { it in 100..599 } ?: -1)
            .put("last_response_age_ms", lastResponseAgeMs.coerceIn(-1L, 86_400_000L))
    }
    internal fun virtualCleanup(detail: VirtualCleanup) =
        emit(Stage.RUN_CLEANUP, Code.VIRTUAL_CLEANUP_DETAIL, 0, 0, -1, -1, virtualCleanup = detail)

    enum class TreeLimit { TIME_LIMIT, NODE_LIMIT, DEPTH_LIMIT, CHILD_LIMIT, CYCLE_DETECTED,
        OUTPUT_LIMIT, REMOTE_UNSPECIFIED, LOCAL_MAX_NODES, LOCAL_CHAR_BUDGET }
    internal data class TreeStats(val collected: Int, val received: Int, val returned: Int,
        val requested: Int, val budgetMs: Int, val limits: Set<TreeLimit>) {
        fun json() = JSONObject().put("collected", collected).put("received", received)
            .put("returned", returned).put("requested", requested).put("time_budget_ms", budgetMs)
            .put("reasons", JSONArray(limits.map { it.name.lowercase() }))
    }
    internal class ScreenTrace(val id: Long, val epoch: Long)
    internal fun nextScreenTrace(): ScreenTrace? = if (enabled) ScreenTrace(sequence.incrementAndGet(), currentEpoch()) else null
    internal fun screenTrace(code: Code, trace: ScreenTrace?, elapsedMs: Long = 0, size: Long = -1,
        count: Int = -1, tree: TreeStats? = null) {
        if (trace != null && enabled) emit(Stage.SCREEN_PIPELINE, code, trace.id, elapsedMs, count.toLong(), size,
            sourceEpoch = trace.epoch, tree = tree)
    }

    internal fun nextMimoPreview(): Long = sequence.incrementAndGet()
    internal fun mimoPreview(code: Code, id: Long, epoch: Long) =
        emit(Stage.MIMO_PREVIEW, code, id, 0, -1, -1, sourceEpoch = epoch)

    internal fun nextDictationStartupTrace(): Long = sequence.incrementAndGet()

    internal fun dictationStartup(code: Code, trace: Long, elapsedMs: Long, sourceEpoch: Long) =
        emit(Stage.DICTATION_STARTUP, code, trace, elapsedMs, -1, -1, sourceEpoch = sourceEpoch)

    // Only fixed milestones, process-local counters and numeric geometry/counts; no search data or IDs.
    internal fun historySearchJump(code: Code, trace: Long = -1, detail: Long = -1) =
        event(Stage.HISTORY_SEARCH_JUMP, code, count = trace, size = detail)

    internal fun nextHistorySearchJumpTrace(): Long = if (enabled) sequence.incrementAndGet() else -1

    internal fun androidRootWrapperDrainWait(elapsedMs: Long, outputComplete: Boolean) =
        emit(Stage.RUN_CLEANUP, Code.TERMINAL_DRAIN_ANDROID_ROOT_WRAPPER_WAIT, 0, elapsedMs,
            if (outputComplete) 1 else 0, -1)

    internal fun terminalCommandUnconfirmed(reason: String, timeoutMs: Long, elapsedMs: Long) =
        emit(Stage.TOOL_EXECUTION, Code.COMMAND_COMPLETION_UNKNOWN, 0, elapsedMs, timeoutMs, -1,
            terminalReason = app.daiyu.android.domain.TerminalUnknownDiagnostic.validatedReason(reason)
                ?: "completion_unconfirmed")

    // One span per batch: cumulative elapsed and worker CPU ms, plus WAL file length.
    // WAL capacity is not a count of changed pages. No path, SQL or conversation IDs.
    internal class DeleteTrace {
        private val epoch = currentEpoch()
        private val id = sequence.incrementAndGet()
        private val start = System.nanoTime()
        private val cpu = android.os.Debug.threadCpuTimeNanos()

        fun mark(code: Code, walBytes: Long) {
            val elapsedMs = (System.nanoTime() - start) / 1_000_000L
            val cpuMs = (android.os.Debug.threadCpuTimeNanos() - cpu) / 1_000_000L
            emit(Stage.CONVERSATION_DELETE, code, id, elapsedMs, cpuMs, walBytes, sourceEpoch = epoch)
        }
    }

    enum class ConversationDeleteBlock {
        EMPTY_SELECTION, NOT_READY, RECOVERY_FAILED, CONTROLLER_CLOSED, DATA_OPERATION, PREPARATION,
        CONVERSATION_CONFIGURATION, CATALOG_READERS, GENERATION_READERS, GENERATION_ENTRY,
        VIRTUAL_DISPLAY_ENTRY, GUI_ENTRY, PENDING_SHIZUKU, PENDING_PLATFORM_ACTION, UNACCEPTED_TOOLS,
        NON_PARALLEL_MAIN_RUN, SELECTED_OWNER_BUSY, IDLE_UNAVAILABLE, LIVE_CHILD_TASKS, MANAGED_TERMINAL_JOBS,
    }

    fun conversationDeleteBlocked(block: ConversationDeleteBlock, selected: Int) {
        val code = if (block == ConversationDeleteBlock.SELECTED_OWNER_BUSY) Code.DELETE_OWNER_BUSY
            else Code.DELETE_GLOBAL_BUSY
        emit(Stage.CONVERSATION_DELETE, code, 0, 0, -1, selected.toLong(), deletionBlock = block)
    }

    internal enum class PreviewPhase { SHOWN, OVERFLOW_LOST, SYSTEM_DISMISS, OUTSIDE_DISMISS, LEFT_COMPOSITION }

    // A single open intent can lose and regain overflow without another tap. Keep its span
    // until the intent leaves composition. No text, agent name, task ID or content hash.
    internal class ChildPreviewTrace(private val rowId: Long?, private val receipt: Boolean) {
        private val epoch = currentEpoch()
        private val span = sequence.incrementAndGet()
        private var visible: Boolean? = null
        private var dismissed = false

        fun visibility(showing: Boolean, bodyChanged: Boolean) {
            if (showing == visible) return
            visible = showing
            record(if (showing) PreviewPhase.SHOWN else PreviewPhase.OVERFLOW_LOST, bodyChanged)
        }

        fun dismiss(outside: Boolean) {
            dismissed = true
            record(if (outside) PreviewPhase.OUTSIDE_DISMISS else PreviewPhase.SYSTEM_DISMISS)
        }

        fun dispose() = record(PreviewPhase.LEFT_COMPOSITION)

        private fun record(phase: PreviewPhase, bodyChanged: Boolean = false) {
            if (!enabled || epoch != currentEpoch()) return
            try {
                val detail = JSONObject().put("phase", phase.name).put("row", rowId).put("receipt", receipt)
                    .put("visible", visible).put("dismiss_requested", dismissed).put("body_changed", bodyChanged)
                emit(Stage.CHAT_PRESENTATION, Code.CHILD_PREVIEW_LIFETIME, span, 0, -1, -1,
                    sourceEpoch = epoch, presentation = detail)
            } catch (_: Throwable) { dropped.incrementAndGet() }
        }
    }

    /** Sparse projection transitions are kept in the runtime ring even if frame capture is saturated. */
    internal fun compressionProjection(beforeNotices: Int, afterNotices: Int, beforeReceipts: Int, afterReceipts: Int,
        addedBoundaries: Int, removedBoundaries: Int, beforeRows: Int, afterRows: Int, sameRowKeys: Boolean,
        sameTail: Boolean, sameTailSource: Boolean, remapped: Boolean) {
        if (!enabled) return
        try {
            val detail = JSONObject().put("notices_before", beforeNotices).put("notices_after", afterNotices)
                .put("receipts_before", beforeReceipts).put("receipts_after", afterReceipts)
                .put("boundaries_added", addedBoundaries).put("boundaries_removed", removedBoundaries)
                .put("rows_before", beforeRows).put("rows_after", afterRows).put("same_row_keys", sameRowKeys)
                .put("same_tail_key", sameTail).put("same_tail_source", sameTailSource).put("remapped", remapped)
            emit(Stage.CHAT_PRESENTATION, Code.COMPRESSION_PROJECTION, 0, 0, -1, -1, presentation = detail)
        } catch (_: Throwable) { dropped.incrementAndGet() }
    }

    /** Distinguish a missing stored receipt from a receipt omitted by the current display anchors. */
    internal fun compressionTimelineRead(stored: Int, matched: Int, anchors: Int, latestCreatedMs: Long,
        latestExactAnchor: Boolean, latestOwnerPresent: Boolean) {
        if (!enabled) return
        try {
            val detail = JSONObject().put("stored", stored).put("matched", matched).put("anchors", anchors)
                .put("latest_created_ms", latestCreatedMs).put("latest_exact_anchor", latestExactAnchor)
                .put("latest_owner_present", latestOwnerPresent)
            emit(Stage.CHAT_PRESENTATION, Code.COMPRESSION_TIMELINE_READ, 0, 0, -1, -1, presentation = detail)
        } catch (_: Throwable) { dropped.incrementAndGet() }
    }

    /** Retain rare card anomalies independently of the high-volume frame trace. */
    internal fun workflowToolStatusChange(scope: Long,
        change: app.daiyu.android.ui.screens.chat.conversation.WorkflowToolStatusWatch.Change,
        running: Boolean, epoch: Long) {
        if (!enabled) return
        try {
            val metrics = JSONObject().put("scope", scope).put("row", change.row)
                .put("previous_state", change.before.state.name).put("state", change.after.state.name)
                .put("previous_activity", change.before.activity.name).put("activity", change.after.activity.name)
                .put("remounted", change.remounted).put("running", running)
            emit(Stage.CHAT_PRESENTATION, Code.WORKFLOW_TOOL_STATUS_CHANGE, 0, 0, -1, -1,
                sourceEpoch = epoch, presentation = metrics)
        } catch (_: Throwable) { dropped.incrementAndGet() }
    }

    internal fun workflowSurfaceGeometry(card: Long, kind: Int, layout: Int, header: Int, painted: Int,
        available: Int, detail: Int, expanded: Boolean, stopped: Boolean, idle: Boolean,
        expectedItems: Int, contentMounted: Boolean, running: Boolean,
        timelineItems: Int = -1, allocatedItems: Int = -1, timelineNatural: Int = -1, timelineExtent: Int = -1,
        row: Long? = null, reply: Long? = null, detailPhase: String? = null) {
        if (!enabled) return
        try {
            val metrics = JSONObject().put("card", card).put("kind", kind).put("layout_px", layout)
                .put("header_px", header).put("painted_px", painted).put("available_px", available)
                .put("full_detail_px", detail).put("expanded", expanded).put("stopped", stopped).put("idle", idle)
                .put("expected_items", expectedItems).put("content_mounted", contentMounted).put("running", running)
                .put("timeline_items", timelineItems).put("allocated_items", allocatedItems)
                .put("timeline_natural_px", timelineNatural).put("timeline_extent_px", timelineExtent)
                .put("row", row).put("reply", reply).put("detail_phase", detailPhase)
            emit(Stage.CHAT_PRESENTATION, Code.WORKFLOW_SURFACE_GEOMETRY, 0, 0, card, painted.toLong(), presentation = metrics)
        } catch (_: Throwable) { dropped.incrementAndGet() }
    }

    internal fun chatPresentation(phase: ChatPresentationPhase, visit: Int, snapshot: ChatPresentationSnapshot) {
        if (directory == null) return
        try {
            val detail = JSONObject().put("phase", phase.name).put("visit", visit).put("flags", snapshot.flags)
                .put("rows", snapshot.rows).put("width", snapshot.width).put("height", snapshot.height)
                .put("missing", snapshot.missing).put("epoch", snapshot.epoch).put("parent", snapshot.parent)
            emit(Stage.CHAT_PRESENTATION, Code.END, 0, 0, visit.toLong(), snapshot.flags, presentation = detail)
        } catch (_: Throwable) { dropped.incrementAndGet() }
    }

    enum class ComposerStep { SEND_DISABLED, APPEND_DISABLED, SEND_TAP, APPEND_TAP, SEND_BUSY, SEND_RESERVED, SEND_WORKER,
        SEND_ACCEPTED, SEND_REJECTED, SEND_UNKNOWN, APPEND_BUSY, APPEND_RESERVED, APPEND_WORKER,
        APPEND_QUEUED, APPEND_REJECTED }
    enum class ComposerSignal { OWN_SUMMARY, OTHER_SUMMARY, OWN_WAIT, OTHER_WAIT, CHILD_SUMMARY,
        IDLE_SUMMARY, OWN_PREPARATION, OTHER_PREPARATION, TEXT_PENDING, ACTIVE, EXCLUSIVE_RUN,
        NOT_READY, DATA_BUSY, CONFIG_BUSY, DEVICE_BUSY, VIDEO_PENDING, FENCED, BROWSER_HELD,
        VIDEO_SESSION, WAIT_DISPLAY, PAGE_INACTIVE, EDITOR_DISABLED, EXITING_EDITOR, COMPRESSION_BLOCK,
        APPEND_UNAVAILABLE, APPEND_PENDING, MEDIA_BLOCK, DICTATION, EDIT_BLOCK,
        CLEANUP_PENDING, CLEANUP_FAILED, DEVICE_CLEANUP_UNKNOWN, COMMAND_DRAIN_UNKNOWN, RECOVERY_REQUIRED }

    fun composerAdmission(step: ComposerStep, flags: MutableSet<ComposerSignal>.() -> Unit) {
        val epoch = generation.get()
        if (!enabled || directory == null) return
        try {
            val observed = java.util.EnumSet.noneOf(ComposerSignal::class.java).apply(flags)
            val detail = JSONObject().put("step", step.name).put("signals", JSONArray(observed.map { it.name }))
            emit(Stage.COMPOSER_ADMISSION, Code.END, sequence.incrementAndGet(), 0, -1, -1,
                presentation = detail, sourceEpoch = epoch)
        } catch (_: Throwable) { dropped.incrementAndGet() }
    }

    enum class AttachmentEntryRoute { FILE_PICKER, FOLDER_PICKER, EXTERNAL_OPEN, UNKNOWN_PICKER;
        companion object {
            fun picker(tree: Boolean?) = when (tree) {
                true -> FOLDER_PICKER
                false -> FILE_PICKER
                null -> UNKNOWN_PICKER
            }
        }
    }
    enum class AttachmentEntryPhase {
        SHEET_CLICK, SHEET_DELIVER, MENU_BLOCKED, LAUNCH_BLOCKED, LAUNCH_REQUESTED, LAUNCH_FAILED,
        PICKER_LEFT, PICKER_REVOKED_ON_PAUSE, RESULT_OK, RESULT_CANCELLED, RESULT_WITHOUT_OWNER,
        RESULT_REJECTED, RESULT_BLOCKED, APPLY_BLOCKED, GRANT_NOT_SAVED, DRAFT_ADDED, DRAFT_NOT_SAVED,
        RECEIVER_STARTED, RECEIVER_RECREATED, SOURCES_REJECTED, SOURCES_ACCEPTED, SOURCE_FAILED,
        COPY_FINISHED, HANDOFF_QUEUED, HANDOFF_REJECTED, RECEIVER_CANCELLED, RECEIVER_FAILED, CHAT_BLOCKED,
    }
    enum class AttachmentEntryReason {
        ACTIVITY_UNUSABLE, SELECTION_NOT_READY, CHAT_NOT_VISIBLE, CONTROLLER_BUSY, ACTIVE_RUN,
        TEXT_SEND_PENDING, EDITOR_OR_MEDIA_BUSY, WRITE_IN_PROGRESS, ANOTHER_ENTRY_PENDING,
        NOT_RESUMED, PICKER_PENDING, OWNER_CHANGED, ENTRY_CHANGED, STALE_EDITOR, REVOKED,
        INVALID_URI, NO_READ_GRANT, SOURCE_UNAVAILABLE, COPY_REJECTED, COPY_FAILED, RECOVERY_FAILED,
    }

    /** Opt-in, bounded breadcrumbs. There is no parameter for a URI, filename, draft or exception. */
    fun attachmentEntry(route: AttachmentEntryRoute, phase: AttachmentEntryPhase,
        reason: AttachmentEntryReason? = null, count: Int? = null, failure: AttachmentAttempt.Failure? = null) {
        if (!enabled || directory == null) return
        val epoch = generation.get()
        try {
            val detail = JSONObject().put("route", route.name).put("phase", phase.name)
            reason?.let { detail.put("reason", it.name) }
            count?.let { detail.put("count", it) }
            failure?.let {
                detail.put("step", it.step.name).put("cause", it.cause.name).put("length_check", it.length.name)
                it.errno?.let { code -> detail.put("errno", code) }
            }
            emit(Stage.ATTACHMENT_ENTRY, Code.END, 0, 0, -1, -1, attachment = detail, sourceEpoch = epoch)
        } catch (_: Throwable) { dropped.incrementAndGet() }
    }

    enum class AttachmentKind { REFERENCE, IMAGE, RASTER, VIDEO }
    enum class AttachmentPhase { REMOVE_REQUEST, REMOVE_APPLIED, REMOVE_REJECTED, PERSISTED, PERSIST_FAILED, PUBLISHED }

    /** Emitted on UI gate changes, not per frame or per video. No media identifiers or content. */
    fun videoRemoveGate(revision: Long, items: Int, routeEnabled: Boolean, selectionBusy: Boolean,
        visible: Boolean, fenced: Boolean, storageFailed: Boolean, recovering: Boolean, pickerOpen: Boolean) {
        if (directory == null) return
        try {
            val detail = JSONObject().put("kind", AttachmentKind.VIDEO.name).put("phase", "REMOVE_GATE")
                .put("route_enabled", routeEnabled).put("selection_busy", selectionBusy).put("visible", visible)
                .put("fenced", fenced).put("storage_failed", storageFailed).put("recovering_or_cleaning", recovering)
                .put("picker_open", pickerOpen)
                .put("remove_enabled", routeEnabled && !selectionBusy && visible && !fenced &&
                    !storageFailed && !recovering && !pickerOpen)
            emit(Stage.COMPOSER_ATTACHMENT, Code.END, 0, 0, revision, items.toLong(), attachment = detail)
        } catch (_: Throwable) { dropped.incrementAndGet() }
    }

    /** Bounded identity-only breadcrumbs survive without enabling verbose runtime tracing. */
    fun composerAttachments(kind: AttachmentKind, phase: AttachmentPhase, owner: String, revision: Long,
        target: String? = null, before: List<String> = emptyList(), after: List<String> = emptyList(),
        accepted: Boolean? = null, persisted: Boolean? = null, visible: Boolean? = null, height: Int? = null) {
        if (directory == null) return
        try {
            fun identity(value: String): String = java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8)).take(12).joinToString("") { "%02x".format(it.toInt() and 255) }
            val detail = JSONObject().put("kind", kind.name).put("phase", phase.name)
                .put("owner_key", identity(owner)).put("draft_revision", revision)
                .put("target_key", target?.let(::identity) ?: JSONObject.NULL)
                .put("before_count", before.size).put("after_count", after.size)
                .put("before_keys", JSONArray(before.take(32).map(::identity)))
                .put("after_keys", JSONArray(after.take(32).map(::identity)))
                .put("accepted", accepted ?: JSONObject.NULL).put("persisted", persisted ?: JSONObject.NULL)
                .put("visible", visible ?: JSONObject.NULL).put("height", height ?: JSONObject.NULL)
            emit(Stage.COMPOSER_ATTACHMENT, Code.END, 0, 0, revision, after.size.toLong(), attachment = detail)
        } catch (_: Throwable) { dropped.incrementAndGet() }
    }

    fun guiResult(code: String, stage: Stage = Stage.GUI_ACTION) {
        try {
        val safe = Code.entries.firstOrNull { it.name == code } ?: Code.REJECTED
        event(stage, safe)
        } catch (_: Throwable) { }
    }

    fun pixels(check: app.daiyu.android.gui.GuiVisualPixels.Check) {
        try {
        emit(Stage.GUI_VALIDATE, check.reason, 0, 0, check.changedTiles?.toLong() ?: -1, check.comparedTiles?.toLong() ?: -1,
            pixels = check)
        } catch (_: Throwable) { }
    }

    internal fun awaitWrites() {
        val done = java.util.concurrent.CountDownLatch(1)
        executor.prestartCoreThread()
        check(executor.queue.offer(Runnable { done.countDown() }, 10, TimeUnit.SECONDS))
        check(done.await(10, TimeUnit.SECONDS))
    }

    private fun checkStalls() {
        val now = System.nanoTime()
        active.values.forEach { span ->
            if (span.epoch != generation.get()) { active.remove(span.id); return@forEach }
            if (now - span.started >= TimeUnit.SECONDS.toNanos(10) &&
                now - span.lastStall >= TimeUnit.SECONDS.toNanos(if (span.lastStall == span.started) 10 else 60)) {
                span.lastStall = now
                emit(span.stage, Code.STALL, span.id, span.elapsed(), span.revision, span.size,
                    owner = span.thread, critical = true, stack = true, sourceEpoch = span.epoch)
            }
        }
    }

    // The controller catches this before Android's crash logger sees it. Keep the sanitized
    // origin separately from the busy trace ring, without changing the failure outcome.
    fun runSliceFailure(failure: Throwable) {
        if (!enabled) return
        try {
            val cause = (failure as? app.daiyu.android.domain.PersistenceException)?.cause ?: failure
            if (cause is OutOfMemoryError) reserve = null
            emit(Stage.RUN_SLICE_FAILURE, if (cause is OutOfMemoryError) Code.OOM else Code.FAILURE,
                0, 0, -1, -1, failure = cause)
        } catch (_: Throwable) { }
    }

    enum class UiOperationStep(val code: Code) {
        GUARD_ACTIVITY(Code.UI_OP_GUARD_ACTIVITY), GUARD_DATA_BUSY(Code.UI_OP_GUARD_DATA_BUSY),
        GUARD_ACTION(Code.UI_OP_GUARD_ACTION), PANE_READ(Code.UI_OP_PANE_READ),
        PANE_PREPARE(Code.UI_OP_PANE_PREPARE), PANE_PUBLISH(Code.UI_OP_PANE_PUBLISH)
    }

    fun uiOperationFailure(step: UiOperationStep, failure: Exception) {
        if (!enabled) return
        emit(Stage.UI_OPERATION_FAILURE, step.code, sequence.incrementAndGet(), 0, -1, -1, failure = failure)
    }

    fun videoFilesCancellation(phase: DiagnosticEvent, revocation: PreparationRevocation?,
        route: app.daiyu.android.ChatController.VideoRouteInvalidation?, tokenCancelled: Boolean) {
        if (!enabled) return
        try {
            val detail = JSONObject().put("phase", phase.name).put("revocation", revocation?.name ?: "NONE")
                .put("video_route", route?.name ?: "NONE").put("token_cancelled", tokenCancelled)
            emit(Stage.VIDEO_FILES_CANCELLATION, Code.FAILURE, sequence.incrementAndGet(), 0, -1, -1,
                sendCancellation = detail)
        } catch (_: Throwable) { }
    }

    fun sendContextCancellation(failure: Exception, revocation: PreparationRevocation?,
        imageSource: ImageSendCancellationSource?, tokenCancelled: Boolean, interrupted: Boolean) {
        if (!enabled) return
        try {
            val detail = JSONObject().put("revocation", revocation?.name ?: "NONE")
                .put("image_source", imageSource?.name ?: "NONE")
                .put("token_cancelled", tokenCancelled).put("worker_interrupted", interrupted)
            emit(Stage.SEND_CONTEXT_CANCELLATION, Code.FAILURE, sequence.incrementAndGet(), 0, -1, -1,
                failure = failure, sendCancellation = detail)
        } catch (_: Throwable) { }
    }

    private fun emit(stage: Stage, code: Code, id: Long, elapsed: Long, revision: Long, size: Long,
        failure: Throwable? = null, owner: Thread = Thread.currentThread(), critical: Boolean = false, stack: Boolean = false, pixels: app.daiyu.android.gui.GuiVisualPixels.Check? = null, sourceEpoch: Long = generation.get(), attachment: JSONObject? = null, presentation: JSONObject? = null, imageSendTimings: ImageSendTimings? = null,
        deletionBlock: ConversationDeleteBlock? = null, terminalReason: String? = null,
        sendCancellation: JSONObject? = null, tree: TreeStats? = null, virtualCleanup: VirtualCleanup? = null,
        lookupProtocol: app.daiyu.android.model.ProviderProtocol? = null, lookup: app.daiyu.android.model.LookupSearchTrace? = null,
        spanEnded: Boolean = false, archiveStep: ArchiveStep? = null) {
        val epoch = sourceEpoch
        if (directory == null || (!enabled && attachment == null && presentation == null) || epoch != generation.get()) return
        // Capture independently before JSON or the bounded general queue can reject the row.
        HeapPeaks.current?.takeIf { it.epoch == epoch }?.runtime(stage, code, id, size, revision, spanEnded)
        try {
            val row = row(stage, code, id, elapsed, revision, size, failure, owner, stack, pixels, attachment, presentation,
                imageSendTimings = imageSendTimings, deletionBlock = deletionBlock, terminalReason = terminalReason,
                sendCancellation = sendCancellation, tree = tree, virtualCleanup = virtualCleanup,
                lookupProtocol = lookupProtocol, lookup = lookup, archiveStep = archiveStep)
            val modelFailure = (failure as? app.daiyu.android.domain.ModelRequestException)?.failure
            val retainProtocol = modelFailure == app.daiyu.android.domain.ModelFailure.PROTOCOL
            val retainTls = modelFailure == app.daiyu.android.domain.ModelFailure.TLS
            executor.execute {
                try { lock.withLock {
                    if (generation.get() != epoch) return@withLock
                    if (stage == Stage.COMPOSER_ADMISSION || stage == Stage.SUPPLEMENT_ADMISSION && code in setOf(
                            Code.SUPPLEMENT_QUEUED, Code.SUPPLEMENT_COMMIT_ACCEPTED, Code.SUPPLEMENT_COMMIT_REJECTED,
                            Code.SUPPLEMENT_COMMIT_UNCONFIRMED, Code.SUPPLEMENT_UI_RECEIPT))
                        appendRetainedRow(COMPOSER_ADMISSIONS, row, limit = COMPOSER_ADMISSION_LIMIT)
                    if (stage == Stage.MIMO_PREVIEW) appendRetainedRow(MIMO_PREVIEWS, row, limit = MIMO_PREVIEW_LIMIT)
                    if (stage == Stage.SCREEN_PIPELINE) appendRetainedRow(SCREEN_EVENTS, row, limit = SCREEN_EVENT_LIMIT)
                    if (stage == Stage.MEDIA_LOOKUP) appendRetainedRow(MEDIA_LOOKUP_FAILURES, row)
                    if (stage == Stage.ARCHIVE_TOOL_PAGE_READ || stage == Stage.ARCHIVE_TOOL_COMPACTED_READ)
                        appendRetainedRow(ARCHIVE_TOOL_FAILURES, row, limit = ARCHIVE_TOOL_FAILURE_LIMIT)
                    if (retainProtocol) appendRetainedRow(PROTOCOL_FAILURES, row)
                    if (retainTls) appendRetainedRow(TLS_FAILURES, row)
                    if (stage == Stage.RUN_SLICE_FAILURE) appendRetainedRow(RUN_SLICE_FAILURES, row)
                    if (sendCancellation != null) appendRetainedRow(SEND_CONTEXT_CANCELLATIONS, row)
                    if (stage == Stage.UI_OPERATION_FAILURE) appendRetainedRow(UI_OPERATION_FAILURES, row)
                    if (stage == Stage.RUN_CLEANUP || code == Code.COMMAND_COMPLETION_UNKNOWN)
                        appendRetainedRow(RUN_CLEANUP_FAILURES, row)
                    if (stage == Stage.ATTACHMENT_ENTRY)
                        appendRetainedRow(ATTACHMENT_ENTRIES, row, limit = ATTACHMENT_ENTRY_LIMIT)
                    if (stage == Stage.HISTORY_SEARCH_JUMP || stage == Stage.HISTORY_SEARCH_READ)
                        appendRetainedRow(HISTORY_SEARCH_JUMPS, row, limit = HISTORY_SEARCH_JUMP_LIMIT)
                    if (stage == Stage.DIAGNOSTIC_PICKER_IME)
                        appendRetainedRow(DIAGNOSTIC_PICKER_IME, row, limit = DIAGNOSTIC_PICKER_IME_LIMIT)
                    if (imageSendTimings != null) appendRetainedRow(IMAGE_SEND_TIMINGS, row)
                    if (code == Code.CHILD_PREVIEW_LIFETIME || code == Code.COMPRESSION_PROJECTION)
                        appendRetainedRow(CHILD_PREVIEWS, row, limit = CHILD_PREVIEW_LIMIT)
                    if (code == Code.WORKFLOW_SURFACE_GEOMETRY) appendRetainedRow(WORKFLOW_GEOMETRY, row)
                    if (code == Code.WORKFLOW_TOOL_STATUS_CHANGE)
                        appendRetainedRow(WORKFLOW_TOOL_STATUS, row, limit = WORKFLOW_TOOL_STATUS_LIMIT)
                    if (stage == Stage.REPLY_HAPTIC && code in toolCardHapticCodes)
                        appendRetainedRow(TOOL_CARD_HAPTICS, row, limit = TOOL_CARD_HAPTIC_LIMIT)
                    if (stage == Stage.CONVERSATION_DELETE && code in setOf(
                            Code.DELETE_OWNER_BUSY, Code.DELETE_GLOBAL_BUSY, Code.DELETE_WORKER_FAILED))
                        appendRetainedRow(CONVERSATION_DELETE_FAILURES, row)
                    if (stage == Stage.CONVERSATION_DELETE && code in setOf(
                            Code.DELETE_WORKER_STARTED, Code.DELETE_TX_WAIT, Code.DELETE_TX_ENTERED,
                            Code.DELETE_COMMIT_BEGIN, Code.DELETE_COMMIT_RETURNED, Code.DELETE_COMPLETED,
                            Code.DELETE_CLEANUP_FINISHED, Code.DELETE_WORKER_FAILED))
                        appendRetainedRow(CONVERSATION_DELETE_TIMINGS, row, limit = 32)
                    val missing = dropped.getAndSet(0)
                    if (missing > 0) append(JSONObject().put("code", Code.DROPPED.name).put("count", missing).toString())
                    append(row)
                } } catch (_: Throwable) { dropped.incrementAndGet() }
            }
        } catch (_: Throwable) { dropped.incrementAndGet() }
    }

    private fun row(stage: Stage, code: Code, id: Long, elapsed: Long, revision: Long, size: Long,
        failure: Throwable?, owner: Thread, stack: Boolean, pixels: app.daiyu.android.gui.GuiVisualPixels.Check? = null, attachment: JSONObject? = null, presentation: JSONObject? = null, imageSendTimings: ImageSendTimings? = null,
        deletionBlock: ConversationDeleteBlock? = null, terminalReason: String? = null,
        sendCancellation: JSONObject? = null, tree: TreeStats? = null, virtualCleanup: VirtualCleanup? = null,
        lookupProtocol: app.daiyu.android.model.ProviderProtocol? = null, lookup: app.daiyu.android.model.LookupSearchTrace? = null,
        archiveStep: ArchiveStep? = null): String {
        val runtime = Runtime.getRuntime()
        val value = JSONObject().put("time_ms", System.currentTimeMillis()).put("stage", stage.name).put("code", code.name)
            .put("process_id", processId).put("process_started_ns", processStartedNs)
            .put("span", id).put("elapsed_ms", elapsed).put("revision_or_count", revision).put("bytes_or_size", size)
            .put("thread_id", owner.id).put("heap_used", runtime.totalMemory() - runtime.freeMemory())
            .put("heap_max", runtime.maxMemory()).put("active_spans", active.size)
        if (archiveStep != null) value.put("archive_step", archiveStep.name)
        // The normal trace can rotate before restart. On the retained OOM path only,
        // copy bounded numeric evidence from the existing ring. Overlap is not an
        // allocation attribution; an overwritten entry cannot be reconstructed.
        if (stage == Stage.RUN_SLICE_FAILURE && code == Code.OOM) {
            try {
                val now = System.nanoTime()
                val epoch = generation.get()
                val live = JSONArray()
                for (span in active.values) {
                    if (span.epoch != epoch || span.started > now) continue
                    live.put(JSONArray().put(span.stage.name).put(span.thread.id)
                        .put(TimeUnit.NANOSECONDS.toMillis(now - span.started)).put(span.size))
                    if (live.length() == 12) break
                }
                value.put("oom_active", live)
                value.put("oom_overlap_10s", frameWorkHistory.overlapping(epoch, now - 10_000_000_000L, now))
            } catch (_: Throwable) { /* Preserve the original failure even without the optional evidence. */ }
        }
        if (code == Code.STALL || (stage == Stage.CHECKPOINT_TRANSACTION && code == Code.END)) {
            checkpointPressure?.appendTo(value)
        }
        if (lookupProtocol != null) value.put("lookup_protocol", lookupProtocol.name)
        if (lookup != null) value.put("lookup_search", lookup.json())
        if (virtualCleanup != null) value.put("virtual_cleanup", virtualCleanup.json())
        if (tree != null) value.put("tree", tree.json())
        if (attachment != null) value.put("attachment", attachment)
        if (presentation != null) value.put("presentation", presentation)
        if (imageSendTimings != null) {
            value.put("image_send_through_ms", imageSendTimings.json())
            imageSendTimings.rejectionJson()?.let { value.put("image_send_acceptance_rejection", it) }
        }
        if (deletionBlock != null) value.put("deletion_blocker", deletionBlock.name)
        if (terminalReason != null) value.put("terminal_reason", terminalReason)
        if (sendCancellation != null) value.put("send_cancellation", sendCancellation)
        if (pixels != null) {
            fun bounds(region: app.daiyu.android.gui.GuiBounds) =
                JSONArray(listOf(region.left, region.top, region.right, region.bottom))
            value.put("dimensions", JSONArray(listOf(pixels.beforeWidth, pixels.beforeHeight, pixels.afterWidth, pixels.afterHeight)))
            value.put("admitted", pixels.accepted).put("pixel_policy", "DIAGNOSTIC_ONLY")
            pixels.targetTileChanged?.let { value.put("target_tile_changed", it) }
            pixels.region?.let { value.put("compared_region", bounds(it)) }
            value.put("changed_tile_bounds", JSONArray().apply { pixels.changedTileBounds.forEach { put(bounds(it)) } })
        }
        val request = failure as? app.daiyu.android.domain.ModelRequestException
        request?.let { problem ->
            value.put("model_failure", problem.failure.name)
            problem.diagnostic?.let { diagnostic ->
                value.put("http_status", diagnostic.httpStatus ?: -1)
                    .put("request_rejection", diagnostic.rejection.name)
                    .put("request_field", diagnostic.field?.name ?: "NONE")
                    .put("provider_code", diagnostic.providerCode?.name ?: "NONE")
                diagnostic.transport?.let { transport ->
                    value.put("transport_phase", transport.phase.name).put("transport_cause", transport.cause.name)
                        .put("request_kind", transport.requestKind.name).put("request_elapsed_ms", transport.requestElapsedMs)
                        .put("stream_elapsed_ms", transport.streamElapsedMs ?: -1).put("sse_frames", transport.sseFrames)
                        .put("last_frame_age_ms", transport.lastFrameAgeMs ?: -1)
                        .put("response_headers_seen", transport.responseHeadersSeen).put("completion_received", transport.completionReceived)
                        .put("eof_seen", transport.eofSeen).put("partial_sse_frame", transport.partialFrame)
                        .put("local_disconnect_requested", transport.localDisconnectRequested)
                        .put("socket_detail", transport.socketDetail.name)
                        .put("stream_stage", transport.streamStage?.name ?: "NONE")
                        .put("stream_issue", transport.streamIssue?.name ?: "NONE")
                    value.putItemIdentity(transport)
                    value.putOutputItemDone(transport)
                    transport.tls?.let { tls ->
                        value.put("tls_stage", tls.stage.name).put("tls_issue", tls.issue.name).put("tls_codex", tls.codex)
                    }
                    transport.announcedToolCalls?.let { value.put("announced_tool_calls", it) }
                    transport.confirmedToolCalls?.let { value.put("confirmed_tool_calls", it) }
                    transport.matchedToolCalls?.let { value.put("matched_tool_calls", it) }
                    if (transport.streamIssue == app.daiyu.android.domain.ModelStreamIssue.TOOL_UNCONFIRMED) {
                        value.put("terminal_item_kinds", JSONObject(transport.terminalItemKinds.mapKeys { it.key.name }))
                        value.put("unconfirmed_slot_kinds", JSONObject(transport.unconfirmedSlotKinds.mapKeys { it.key.name }))
                        transport.terminalOutputCount?.let { value.put("terminal_output_count", it) }
                        transport.announcedSlotMin?.let { value.put("announced_slot_min", it) }
                        transport.announcedSlotMax?.let { value.put("announced_slot_max", it) }
                    }
                }
            }
        }
        if (stage == Stage.UI_OPERATION_FAILURE && failure != null) {
            val type = failure.javaClass.name
            if (listOf("app.daiyu.android.", "java.", "android.", "kotlin.", "kotlinx.").any { type.startsWith(it) } &&
                type.matches(Regex("[A-Za-z0-9_.$]{1,200}"))) value.put("exception_type", type)
        }
        if (failure != null || stack) {
            value.put("failure_kind", when (failure) {
                is OutOfMemoryError -> "OOM"
                is InterruptedException, is java.util.concurrent.CancellationException -> "CANCELLED"
                null -> "NONE"
                else -> "EXCEPTION"
            })
            val frames = failure?.stackTrace ?: owner.stackTrace
            value.put("frames", JSONArray().apply { frames.filter { frame ->
                frame.className.matches(Regex("[A-Za-z0-9_.$]{1,200}")) &&
                    frame.methodName.matches(Regex("[A-Za-z0-9_$<>-]{1,120}")) &&
                    listOf("app.daiyu.android.", "java.", "kotlin.", "android.", "kotlinx.").any { frame.className.startsWith(it) }
            }.take(16).forEach { frame ->
                put(JSONObject().put("class", frame.className.take(200)).put("method", frame.methodName.take(120))
                    .put("line", frame.lineNumber))
            } })
        }
        return value.toString()
    }

    private fun fatal(failure: Throwable, thread: Thread) {
        if (failure is OutOfMemoryError) reserve = null
        val epoch = generation.get()
        if (!enabled) return
        try {
            val emergency = Thread({ writeFatalAtEpoch(failure, thread, epoch) },
                "daiyu-fatal-diagnostic").apply { isDaemon = true }
            emergency.start()
            emergency.join(150) // Never hold up Android's original fatal handler on a stalled writer.
        } catch (_: Throwable) { }
    }

    private fun writeFatalAtEpoch(failure: Throwable, thread: Thread, epoch: Long) {
        if (!lock.tryLock()) return
        try {
            if (!enabled || generation.get() != epoch) return
            active.values.take(32).forEach { span -> append(row(span.stage, Code.STALL, span.id,
                span.elapsed(), span.revision, span.size, null, span.thread, false)) }
            append(row(Stage.RUN, if (failure is OutOfMemoryError) Code.OOM else Code.FAILURE,
                0, 0, -1, -1, failure, thread, true))
            DmrRecorder.checkpoint(force = true)
        } catch (_: Throwable) { } finally { lock.unlock() }
    }

    // The noisy UI ring can rotate in seconds. Keep a bounded tail per retained category.
    private fun appendRetainedRow(name: String, row: String, limit: Int = 8) {
        val root = directory ?: return
        check(root.isDirectory || root.mkdirs())
        val file = File(root, name)
        val rows = if (file.isFile && file.length() <= 128 * 1024) file.readLines().takeLast(limit - 1) else emptyList()
        val tmp = File(root, "$name.tmp")
        try {
            tmp.writeText((rows + row).joinToString("\n", postfix = "\n"))
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
    }

    private fun append(text: String) {
        val root = directory ?: return
        check(root.isDirectory || root.mkdirs())
        val current = File(root, "trace-0.jsonl")
        val bytes = (text + "\n").toByteArray(Charsets.UTF_8)
        require(bytes.size <= 16 * 1024)
        if (current.length() + bytes.size > FILE_BYTES) {
            File(root, "trace-2.jsonl").delete()
            File(root, "trace-1.jsonl").takeIf { it.exists() }?.let { check(it.renameTo(File(root, "trace-2.jsonl"))) }
            if (current.exists()) check(current.renameTo(File(root, "trace-1.jsonl")))
        }
        current.appendBytes(bytes)
    }

    fun childTask(event: app.daiyu.android.domain.delegation.ChildTaskDiagnosticEvent) {
        val epoch = generation.get()
        if (directory == null || !enabled) return
        val time = System.currentTimeMillis()
        try {
            val row = JSONObject().put("time_ms", time).put("stage", "CHILD_TASK").put("code", event.phase.name)
                .put("conversation_id", event.owner.conversationId).put("parent_run_id", event.owner.parentRunId)
                .put("task_group_id", event.owner.taskGroupId).put("child_run_id", event.owner.childRunId)
                .put("generation", event.owner.generation).put("assigned_profile_id", event.profileId)
                .put("original_role", event.role?.name ?: JSONObject.NULL)
                .put("provider_id", event.model?.providerId ?: JSONObject.NULL)
                .put("model_id", event.model?.modelId ?: JSONObject.NULL)
                .put("request_id", event.request?.requestId ?: JSONObject.NULL)
                .put("attempt_id", event.request?.attemptId ?: JSONObject.NULL)
                .put("request_operation", event.request?.operation?.name ?: JSONObject.NULL)
                .put("request_sequence", event.requestSequence ?: JSONObject.NULL).toString()
            executor.execute {
                try { lock.withLock {
                    if (enabled && generation.get() == epoch) {
                        val missing = childDropped.getAndSet(0)
                        if (missing > 0) append(JSONObject().put("time_ms", time).put("stage", "CHILD_TASK")
                            .put("code", "DROPPED").put("count", missing).toString())
                        append(row)
                    }
                } }
                catch (_: Throwable) { childDropped.incrementAndGet() }
            }
        } catch (_: Throwable) { childDropped.incrementAndGet() }
    }

    fun beginNativeModelStream(): ModelStreamProgress.Request? =
        if (enabled && directory != null) modelStreamProgress.begin() else null

    private const val ST_BALANCE_FILE = "st-balance.jsonl"
    internal enum class StBalanceEvent {
        GROUP_BLOCKED, GROUP_FAILED, BALANCE_DISABLED, COOLDOWN_EMPTY, COOLDOWN_AVAILABLE,
        NULL_USER_QUOTA, ROOT_USER_QUOTA, MISSING_QUOTA_ALLOWED, MISSING_QUOTA_DISABLED,
        SHEET_TOKEN_ONLY, SHEET_CACHE_HINT, SHEET_QUOTA_ALLOWED, SHEET_QUOTA_DISABLED,
        SHEET_OTHER_SHAPE, SHEET_PARSER_MISMATCH, SHEET_UNVERIFIED, SHEET_NO_SAMPLE,
        CARD_AUTO_NOT_ENABLED, CARD_AUTO_MISSING, CARD_AUTO_NULL_QUOTA, CARD_AUTO_FORMAT, CARD_AUTO_DENIED, CARD_AUTO_LIMITED,
        TOKEN_OK, NO_USER_QUOTA, NO_ACCOUNT_AMOUNT, INVALID_AMOUNT, API_DENIED, HTTP_DENIED,
        RATE_LIMITED, HTTP_ERROR, NETWORK_ERROR, INVALID_RESPONSE,
        CARD_AUTO_EMPTY, CARD_AUTO_AVAILABLE, CARD_INDEPENDENT_EMPTY, CARD_INDEPENDENT_AVAILABLE, CARD_HIDDEN
    }

    // Closed categories only. No account identity, request data, amounts, or exception text.
    internal fun stBalance(epoch: Long, event: StBalanceEvent) {
        if (!enabled) return
        try {
            retainAttempt(ST_BALANCE_FILE, 48, epoch, JSONObject().put("time_ms", System.currentTimeMillis())
                .put("stage", "ST_BALANCE").put("code", event.name))
        } catch (_: Exception) { /* Diagnostics must not affect balance queries. */ }
    }

    // Not part of the shared 256-row export: unrelated render events must not evict a batch.
    private const val VIDEO_CHAT_FILE = "video-chat-attempts.jsonl"
    private const val VIDEO_CHAT_LIMIT = 96
    internal fun beginVideoChat(protocol: app.daiyu.android.model.ProviderProtocol, hasImage: Boolean,
        option: app.daiyu.android.model.generation.MediaOption): VideoChatTrace? {
        val epoch = currentEpoch()
        if (!enabled || directory == null) return null
        return VideoChatTrace(sequence.incrementAndGet(), protocol, hasImage, option) { row ->
            retainAttempt(VIDEO_CHAT_FILE, VIDEO_CHAT_LIMIT, epoch, row.put("process_started_ns", processStartedNs))
        }
    }
    internal fun replyVideoLoad(epoch: Long, phase: ReplyVideoLoad.Phase, reason: ReplyVideoLoad.Reason?,
        status: Int, declared: Long, written: Long, body: ReplyVideoLoad.Body,
        inspection: app.daiyu.android.media.video.AndroidVideoInspector.Step?, elapsed: Long,
        info: app.daiyu.android.media.video.VideoMetadata?, rotation: Int?) {
        if (!enabled || epoch != generation.get()) return
        try {
            retainAttempt(VIDEO_CHAT_FILE, VIDEO_CHAT_LIMIT, epoch, JSONObject()
                .put("time_ms", System.currentTimeMillis()).put("stage", "REPLY_VIDEO_LOAD")
                .put("step", phase.name).put("code", reason?.name ?: "VERIFIED")
                .put("http_status", status.takeIf { it in 100..599 } ?: -1).put("body_kind", body.name)
                .put("declared_bytes", declared).put("written_bytes", written).put("elapsed_ms", elapsed)
                .put("inspection", inspection?.name ?: "NONE").apply {
                    if (reason == null && info != null) {
                        put("width_px", info.width).put("height_px", info.height).put("duration_ms", info.durationMs)
                        rotation?.let { put("rotation_deg", it) }
                    }
                })
        } catch (_: Exception) { dropped.incrementAndGet() }
    }
    internal fun exportVideoChat() = exportAttempts(VIDEO_CHAT_FILE, VIDEO_CHAT_LIMIT)
    private const val SUMMARY_FILE = "summary-attempts.jsonl"
    private const val SUMMARY_LIMIT = 96
    private const val RECONNECT_FILE = "reconnect-attempts.jsonl"
    private const val RECONNECT_LIMIT = 192
    private const val LINUX_INSTALL_FILE = "linux-install-attempts.jsonl"
    private const val LINUX_INSTALL_LIMIT = 96
    internal fun retainLinuxInstall(epoch: Long, row: JSONObject) =
        retainAttempt(LINUX_INSTALL_FILE, LINUX_INSTALL_LIMIT, epoch, row)
    internal fun exportLinuxInstalls(): JSONArray = exportAttempts(LINUX_INSTALL_FILE, LINUX_INSTALL_LIMIT)
    internal fun retainSummary(epoch: Long, row: JSONObject) = retainAttempt(SUMMARY_FILE, SUMMARY_LIMIT, epoch, row)
    internal fun retainReconnect(epoch: Long, row: JSONObject) = retainAttempt(RECONNECT_FILE, RECONNECT_LIMIT, epoch, row)
    private fun retainAttempt(name: String, limit: Int, epoch: Long, row: JSONObject) {
        if (!enabled || directory == null || epoch != generation.get()) return
        try {
            val line = row.toString()
            if (line.toByteArray().size > (120 * 1024) / limit) { dropped.incrementAndGet(); return }
            executor.execute {
                try { lock.withLock {
                    if (enabled && epoch == generation.get()) appendRetainedRow(name, line, limit)
                } } catch (_: Exception) { dropped.incrementAndGet() }
            }
        } catch (_: Exception) { dropped.incrementAndGet() }
    }

    internal fun exportSummaries(): JSONArray = exportAttempts(SUMMARY_FILE, SUMMARY_LIMIT)
    internal fun exportReconnects(): JSONArray = exportAttempts(RECONNECT_FILE, RECONNECT_LIMIT)
    private fun exportAttempts(name: String, limit: Int): JSONArray = lock.withLock {
        val rows = JSONArray()
        val root = directory ?: return@withLock rows
        val file = File(root, name)
        try {
            if (file.isFile && file.length() <= 128 * 1024) file.readLines().takeLast(limit).forEach { line ->
                try { rows.put(JSONObject(line)) } catch (_: org.json.JSONException) { }
            }
        } catch (_: java.io.IOException) { }
        rows
    }

    fun exportModelStreams(): JSONArray = modelStreamProgress.export()

    fun recordReplyBodyDraw(source: Long, owner: Long, chars: Int, start: Int, end: Int,
        cursor: Int?, drawn: Boolean) {
        if (enabled) replyBodyDrawTrace.observe(source, owner, chars, start, end, cursor, drawn)
    }

    fun exportReplyBodyDraws(): JSONArray = replyBodyDrawTrace.export()

    // Isolate message deletion from both the high-volume runtime queue and conversation deletion.
    enum class DeleteStep {
        DOWN_ENABLED, DOWN_COVERED, DOWN_INTERACTION_DISABLED, DOWN_ROW_DISABLED, DOWN_MUTATION_DISABLED,
        TAP, OWNER_CHANGED, MUTATION_BUSY, SNAPSHOT_ABSENT, PROMPT_CREATED, PROMPT_MOUNTED, DISMISSED,
        CONFIRM_DOWN, CONFIRM_CLICK, CONFIRM_IGNORED, CONFIRM_DISPATCH,
        OWNER_INVALIDATED, BINDING_SAME_SNAPSHOT, BINDING_CHANGED, CURRENT_CHECK_FAILED,
        HOST_BUSY, NO_TARGET, ADMITTED, NOT_ADMITTED, VALIDATING, VALIDATED, WRITE_STARTED,
        COMMITTED, REJECTED, UNKNOWN, RECEIPT_STALE, RECEIPT_CURRENT, REFRESH_REQUESTED,
    }

    fun messageDelete(step: DeleteStep) {
        val epoch = generation.get()
        if (!enabled) return
        synchronized(messageDeletes) {
            if (!enabled || generation.get() != epoch) return
            if (messageDeletes.size == MESSAGE_DELETE_LIMIT) messageDeletes.removeFirst()
            messageDeletes.addLast(System.currentTimeMillis() to step)
        }
    }

    fun exportMessageDeletes(): JSONArray {
        val snapshot = synchronized(messageDeletes) { messageDeletes.toList() }
        return JSONArray().apply {
            snapshot.forEach { (time, step) -> put(JSONObject().put("time_ms", time).put("code", step.name)) }
        }
    }

    internal fun regenerationEvent(code: Code) {
        val epoch = generation.get()
        if (!enabled) return
        synchronized(regenerationEvents) {
            if (!enabled || generation.get() != epoch) return
            if (regenerationEvents.size == REGENERATION_LIMIT) regenerationEvents.removeFirst()
            regenerationEvents.addLast(RegenerationEvent(System.currentTimeMillis(), code))
        }
        event(Stage.UI_DISPATCH, code, sourceEpoch = epoch)
    }

    internal fun exportRegeneration(): JSONArray {
        val snapshot = synchronized(regenerationEvents) { regenerationEvents.toList() }
        return JSONArray().apply {
            snapshot.forEach { put(JSONObject().put("time_ms", it.time).put("code", it.code.name)) }
        }
    }

    fun exportChildTasks(): JSONArray {
        awaitWrites()
        return exportLocked(childOnly = true)
    }

    internal fun exportDmr(): JSONArray = lock.withLock { DmrRecorder.export(directory) }
    internal fun exportHeapPeaks(): JSONArray = lock.withLock { HeapPeaks.export(directory) }

    fun export(): JSONArray {
        awaitWrites()
        return exportLocked()
    }

    private fun exportLocked(childOnly: Boolean = false): JSONArray = lock.withLock {
        val root = directory ?: return@withLock JSONArray()
        val rows = java.util.ArrayDeque<JSONObject>()
        for (i in 2 downTo 0) {
            val file = File(root, "trace-$i.jsonl")
            if (!file.exists() || file.length() > FILE_BYTES) continue
            file.useLines { lines -> lines.forEach { line ->
                if (line.length <= 16 * 1024) try {
                    val value = JSONObject(line)
                    if (!childOnly || value.optString("stage") == "CHILD_TASK") {
                        rows.addLast(value); if (rows.size > (if (childOnly) 1024 else 256)) rows.removeFirst()
                    }
                } catch (_: Exception) { }
            } }
        }
        if (childOnly) return@withLock JSONArray(rows.toList())
        val retained = retainedTraceFiles.flatMap { name ->
            val file = File(root, name)
            if (file.isFile && file.length() <= 128 * 1024) {
                val limit = when (name) {
                    TEXT_SEND_WIRE -> 24
                    CONVERSATION_DELETE_TIMINGS -> 32
                    MIMO_PREVIEWS -> MIMO_PREVIEW_LIMIT
                    SCREEN_EVENTS -> SCREEN_EVENT_LIMIT
                    CHILD_PREVIEWS -> CHILD_PREVIEW_LIMIT
                    WORKFLOW_TOOL_STATUS -> WORKFLOW_TOOL_STATUS_LIMIT
                    TOOL_CARD_HAPTICS -> TOOL_CARD_HAPTIC_LIMIT
                    COMPOSER_ADMISSIONS -> COMPOSER_ADMISSION_LIMIT
                    ATTACHMENT_ENTRIES -> ATTACHMENT_ENTRY_LIMIT
                    HISTORY_SEARCH_JUMPS -> HISTORY_SEARCH_JUMP_LIMIT
                    DIAGNOSTIC_PICKER_IME -> DIAGNOSTIC_PICKER_IME_LIMIT
                    else -> 8
                }
                file.readLines().takeLast(limit).mapNotNull { line ->
                    try { JSONObject(line) } catch (_: org.json.JSONException) { null }
                }
            } else emptyList()
        }
        val present = rows.mapTo(mutableSetOf()) { it.toString() }
        val missing = retained.filter { present.add(it.toString()) }
            .sortedBy { it.optLong("time_ms", Long.MAX_VALUE) }.takeLast(256)
        if (missing.isEmpty()) JSONArray(rows.toList())
        else JSONArray((rows.toList().takeLast(256 - missing.size) + missing)
            .sortedBy { it.optLong("time_ms", Long.MAX_VALUE) })
    }

    fun clear() = lock.withLock {
        backGeneration.incrementAndGet()
        generation.incrementAndGet()
        checkpointPressure = if (enabled) CheckpointPressure() else null
        active.clear()
        modelStreamProgress.clear()
        replyBodyDrawTrace.clear()
        DmrRecorder.reset(directory, processStartedNs, generation.get(), enabled, clear = true)
        HeapPeaks.reset(directory, generation.get(), processStartedNs, enabled, clear = true)
        synchronized(regenerationEvents) { regenerationEvents.clear() }
        synchronized(messageDeletes) { messageDeletes.clear() }
        directory?.let { root ->
            for (name in (0..2).map { "trace-$it.jsonl" } + (retainedTraceFiles + VIDEO_CHAT_FILE + SUMMARY_FILE + RECONNECT_FILE + LINUX_INSTALL_FILE).flatMap { listOf(it, "$it.tmp") })
                File(root, name).let { check(!it.exists() || it.delete()) }
        }
        dropped.set(0)
        childDropped.set(0)
    }

    private const val ARCHIVE_TOOL_FAILURE_LIMIT = 32
    private const val ARCHIVE_TOOL_FAILURES = "archive-tool-failures.jsonl"
    private const val MEDIA_LOOKUP_FAILURES = "media-lookup-failures.jsonl"
    private const val MEDIA_LOOKUP_EVIDENCE = "media-lookup-evidence.jsonl"
    private const val MEDIA_LOOKUP_EVIDENCE_ROW_BYTES = 60 * 1024
    private const val TLS_FAILURES = "model-tls-failures.jsonl"
    private const val PROTOCOL_FAILURES = "tool-unconfirmed.jsonl"
    private const val RUN_CLEANUP_FAILURES = "run-cleanup-failures.jsonl"
    private const val RUN_SLICE_FAILURES = "run-slice-failures.jsonl"
    private const val SEND_CONTEXT_CANCELLATIONS = "send-context-cancellations.jsonl"
    private const val UI_OPERATION_FAILURES = "ui-operation-failures.jsonl"
    private const val TEXT_SEND_WIRE = "text-send-wire.jsonl"
    internal fun retainTextWire(epoch: Long, row: JSONObject) = retainAttempt(TEXT_SEND_WIRE, 24, epoch, row)
    private const val TEXT_SEND_TIMINGS = "text-send-timings.jsonl"
    internal fun retainTextSend(epoch: Long, row: JSONObject) = retainAttempt(TEXT_SEND_TIMINGS, 8, epoch, row)
    private const val IMAGE_SEND_TIMINGS = "image-send-timings.jsonl"
    private const val WORKFLOW_TOOL_STATUS = "workflow-tool-status.jsonl"
    private const val WORKFLOW_TOOL_STATUS_LIMIT = 32
    private const val CHILD_PREVIEWS = "child-previews.jsonl"
    private const val CHILD_PREVIEW_LIMIT = 48
    private const val WORKFLOW_GEOMETRY = "workflow-geometry.jsonl"
    private const val BACK_GESTURES = "back-gestures.jsonl"
    private const val CHAT_RECOVERY = "chat-recovery.jsonl"
    private const val CONVERSATION_DELETE_TIMINGS = "conversation-delete-timings.jsonl"
    private const val CONVERSATION_DELETE_FAILURES = "conversation-delete-failures.jsonl"
    private const val COMPOSER_ADMISSION_LIMIT = 64
    private const val COMPOSER_ADMISSIONS = "composer-admissions.jsonl"
    private const val ATTACHMENT_ENTRY_LIMIT = 48
    private const val ATTACHMENT_ENTRIES = "attachment-entries.jsonl"
    private const val HISTORY_SEARCH_JUMP_LIMIT = 48
    private const val HISTORY_SEARCH_JUMPS = "history-search-jumps.jsonl"
    private const val DIAGNOSTIC_PICKER_IME_LIMIT = 32
    private const val DIAGNOSTIC_PICKER_IME = "diagnostic-picker-ime.jsonl"
    private const val MIMO_PREVIEWS = "mimo-previews.jsonl"
    private const val MIMO_PREVIEW_LIMIT = 48
    private const val SCREEN_EVENT_LIMIT = 96
    private const val SCREEN_EVENTS = "screen-pipeline.jsonl"
    private const val TOOL_CARD_HAPTIC_LIMIT = 64
    private const val TOOL_CARD_HAPTICS = "tool-card-haptics.jsonl"
    private val toolCardHapticCodes = setOf(Code.TOOL_CARD_ARRIVAL, Code.TOOL_CARD_DRAW, Code.TOOL_CARD_MOTOR,
        Code.TOOL_CARD_PAINT_ACCEPTED, Code.TOOL_CARD_PAINT_REJECTED, Code.TOOL_CARD_MOTOR_SKIPPED, Code.TOOL_CARD_MOTOR_REJECTED)
    private val retainedTraceFiles = listOf(ARCHIVE_TOOL_FAILURES, ST_BALANCE_FILE, SCREEN_EVENTS, PROTOCOL_FAILURES, TLS_FAILURES, RUN_SLICE_FAILURES, SEND_CONTEXT_CANCELLATIONS, IMAGE_SEND_TIMINGS, TEXT_SEND_TIMINGS, TEXT_SEND_WIRE,
        CHILD_PREVIEWS, WORKFLOW_GEOMETRY, WORKFLOW_TOOL_STATUS, CHAT_RECOVERY, BACK_GESTURES, CONVERSATION_DELETE_FAILURES, CONVERSATION_DELETE_TIMINGS, RUN_CLEANUP_FAILURES, TOOL_CARD_HAPTICS,
        COMPOSER_ADMISSIONS, ATTACHMENT_ENTRIES, HISTORY_SEARCH_JUMPS, DIAGNOSTIC_PICKER_IME, UI_OPERATION_FAILURES, MIMO_PREVIEWS, MEDIA_LOOKUP_FAILURES, MEDIA_LOOKUP_EVIDENCE)
    internal const val FILE_BYTES = 512 * 1024
}
