package app.conduit.android.push

import app.conduit.android.data.tr
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.proto.HermesCallsStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * One notification alert discovered directly from the authenticated Hermes
 * dashboard over Direct Connection (no third-party relay or FCM required).
 */
data class DirectAlert(
    val id: String,
    val type: String,
    val profile: String?,
    val sessionId: String?,
    val durableSessionId: String? = null,
    val roomId: String? = null,
    val sessionTitle: String? = null,
    val title: String? = null,
    val body: String? = null,
    val collapseId: String? = null,
    val isPrivatePulse: Boolean = false,
    val decision: JsonObject? = null,
    val call: JsonObject? = null,
    /** When the host placed the call (epoch seconds, the rings feed's `at`); null for relay/`/waiting` alerts. */
    val sentAtSeconds: Double? = null,
    /** The bot's own name for its profile (the rings feed's `name`); null when the alert carries none. */
    val profileName: String? = null,
)

/** One row of the host's rings feed (`GET /calls/rings`): a call the host placed, or one settled since. */
data class RingFeedRow(
    val id: String,
    val kindWire: String?,
    val title: String?,
    val reason: String?,
    val sessionIds: List<String>,
    val name: String?,
    val heading: String?,
    val body: String?,
    val atSeconds: Double,
    val changedSeconds: Double,
    /** `ringing`, `answered`, `declined`, or `missed` (the host's ring states). */
    val state: String,
)

/** One rings-feed answer: its rows (oldest change first) and the host's `now` (epoch seconds). */
data class RingFeedPage(
    val rows: List<RingFeedRow>,
    val nowSeconds: Double?,
)

/**
 * Day-1 zero-config Direct Connection watcher.
 *
 * Polls `/api/plugins/conduit_push/waiting` (profile-scoped),
 * `/api/plugins/conduit_push/calls/rings` (profile-scoped), and
 * `/api/plugins/conduit_push/pulse/feed` (root-scoped) over the existing
 * authenticated [DashboardRequest] pipeline, deduplicates items through
 * [DirectPollMemory] so the same approval, question, reply, call, or Pulse card
 * never notifies twice, and dispatches alerts to [onAlert] ([PushNotifier]).
 *
 * The rings feed is how a Direct (relay-unpaired) profile hears a call at all:
 * the host records a call there when a relay-unpaired profile has a computer
 * asking for rings (polling this feed is that ask: `call_rings` notes the
 * computer on every poll), and the call then rings through the same
 * `call.requested` plan the relay path uses. Each sweep also reads the
 * profile's call settings once (when [callsStatus] is wired) and only polls
 * rings while calls are enabled for the profile.
 *
 * Older hosts returning HTTP 404/405/501 on any endpoint are backed off
 * quietly for [unsupportedBackoffMs] with zero spam; transient network errors
 * use exponential backoff capped at [maxBackoffMs].
 */
class DirectHostPushWatcher(
    private val dashboard: DashboardRequest,
    private val activeProfile: () -> String,
    private val isSignedIn: () -> Boolean,
    private val memory: DirectPollMemory,
    private val onAlert: (DirectAlert) -> Unit,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val maxBackoffMs: Long = MAX_BACKOFF_MS,
    private val unsupportedBackoffMs: Long = UNSUPPORTED_BACKOFF_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * The profile's call settings (`GET /calls`), read once per sweep to gate
     * rings polling; null (unwired) means no gate. A null or failed answer
     * fails closed for that sweep: this cycle's rings wait for the next one.
     */
    private val callsStatus: (suspend (String) -> HermesCallsStatus?)? = null,
    /**
     * Whether reply-ready notifications are turned on for a profile (the
     * push store's registration preferences, or Direct Connection armed
     * when there is no relay registration). Gates only the `/waiting`
     * replies feed: without it the sweep still posts approvals, questions
     * and Pulse, but asks the host for no `after=` cursor and dispatches
     * no reply rows the host answers anyway. Null (unwired) means no gate,
     * as with [callsStatus]; a provider that throws fails closed.
     */
    private val notificationsEnabled: ((String) -> Boolean)? = null,
) {
    private val pollMutex = Mutex()
    private val loopLock = Any()

    @Volatile
    private var loopJob: Job? = null

    @Volatile
    private var consecutiveFailures: Int = 0

    @Volatile
    private var waitingUnsupportedUntilMs: Long = 0L

    @Volatile
    private var pulseUnsupportedUntilMs: Long = 0L

    @Volatile
    private var ringsUnsupportedUntilMs: Long = 0L

    /** Per-profile rings-feed cursor (epoch seconds); touched only under [pollMutex], like the polls it serves. */
    private val ringCursors = mutableMapOf<String, Double>()

    /** Per-profile replies-feed cursor (epoch seconds, the feed rows' `at`); touched only under [pollMutex]. */
    private val replyCursors = mutableMapOf<String, Double>()

    val isRunning: Boolean
        get() = loopJob?.isActive == true

    /** Starts the foreground periodic polling loop if not already active. */
    fun start(scope: CoroutineScope) {
        synchronized(loopLock) {
            if (loopJob?.isActive == true) return
            loopJob = scope.launch {
                while (currentCoroutineContext().isActive) {
                    pollOnce()
                    delay(nextDelayMs())
                }
            }
        }
    }

    /** Stops the foreground polling loop (background [DirectPushJobService] runs independently). */
    fun stop() {
        synchronized(loopLock) {
            loopJob?.cancel()
            loopJob = null
        }
    }

    /** Triggers an immediate one-shot check (e.g., on foreground/resume or when Direct is enabled). */
    fun checkNow(scope: CoroutineScope) {
        scope.launch {
            pollOnce()
        }
    }

    /** Clears backoff timers (e.g., after the user signs into a new dashboard or taps Refresh). */
    fun resetBackoff() {
        consecutiveFailures = 0
        waitingUnsupportedUntilMs = 0L
        pulseUnsupportedUntilMs = 0L
        ringsUnsupportedUntilMs = 0L
    }

    /**
     * Runs one sweep of `/waiting`, `/calls/rings`, and `/pulse/feed`, returning
     * the number of newly announced alerts. Safe to call from both foreground
     * loops and [DirectPushJobService].
     */
    suspend fun pollOnce(profileOverride: String? = null): Int = pollMutex.withLock {
        if (!isSignedIn()) return@withLock 0
        val profile = (profileOverride ?: activeProfile()).trim().ifEmpty { DEFAULT_PROFILE }
        val nowMs = clock()
        var dispatched = 0
        var anySuccess = false
        var anyTransientError = false

        if (nowMs >= waitingUnsupportedUntilMs) {
            when (val result = pollWaiting(profile)) {
                is PollOutcome.Ok -> {
                    dispatched += result.dispatched
                    anySuccess = true
                }
                PollOutcome.Unsupported -> {
                    waitingUnsupportedUntilMs = nowMs + unsupportedBackoffMs
                }
                PollOutcome.TransientError -> {
                    anyTransientError = true
                }
            }
        }

        if (nowMs >= ringsUnsupportedUntilMs && ringsGateAllows(profile)) {
            when (val result = pollRings(profile)) {
                is PollOutcome.Ok -> {
                    dispatched += result.dispatched
                    anySuccess = true
                }
                PollOutcome.Unsupported -> {
                    ringsUnsupportedUntilMs = nowMs + unsupportedBackoffMs
                }
                PollOutcome.TransientError -> {
                    anyTransientError = true
                }
            }
        }

        if (nowMs >= pulseUnsupportedUntilMs) {
            when (val result = pollPulseFeed()) {
                is PollOutcome.Ok -> {
                    dispatched += result.dispatched
                    anySuccess = true
                }
                PollOutcome.Unsupported -> {
                    pulseUnsupportedUntilMs = nowMs + unsupportedBackoffMs
                }
                PollOutcome.TransientError -> {
                    anyTransientError = true
                }
            }
        }

        consecutiveFailures = when {
            anySuccess -> 0
            anyTransientError -> (consecutiveFailures + 1).coerceAtMost(MAX_BACKOFF_SHIFT)
            else -> consecutiveFailures
        }
        dispatched
    }

    /**
     * Whether the replies feed may be asked for this sweep: notifications
     * are on for [profile]. Unwired ([notificationsEnabled] null) keeps the
     * pre-feed behavior: no gate.
     */
    internal fun repliesGateAllows(profile: String): Boolean {
        val provider = notificationsEnabled ?: return true
        return try {
            provider(profile)
        } catch (_: Throwable) {
            false
        }
    }

    internal suspend fun pollWaiting(profile: String): PollOutcome {
        // The replies feed rides this same request: with the gate on, the
        // profile's cursor goes out as `after=` (an older host ignores the
        // unknown parameter and answers no replies, which the parser reads
        // as no alerts and the cursor simply never moves). With it off, no
        // cursor is sent and no reply row is claimed or dispatched below.
        val repliesAllowed = repliesGateAllows(profile)
        val query = if (repliesAllowed) {
            replyCursors[profile]?.let { cursor -> listOf("after" to cursor.toString()) } ?: emptyList()
        } else {
            emptyList()
        }
        val response = try {
            dashboard.request("GET", WAITING_PATH, profile, query, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DashboardHttpException) {
            return if (e.status in UNSUPPORTED_HTTP_STATUSES) PollOutcome.Unsupported else PollOutcome.TransientError
        } catch (_: Throwable) {
            return PollOutcome.TransientError
        }

        var count = 0
        var handledReplyAt: Double? = null
        for (alert in parseWaitingAlerts(response, profile)) {
            // Only top-level `replies` rows carry the feed's `at` cursor;
            // a `waiting` row that is itself a reply never moves it.
            val feedReplyAt = alert.sentAtSeconds?.takeIf {
                alert.type == "response.ready" && alert.id.startsWith("reply:")
            }
            if (!repliesAllowed && feedReplyAt != null) continue
            if (!memory.claim(alert.id)) {
                feedReplyAt?.let { handledReplyAt = maxOf(handledReplyAt ?: it, it) }
                continue
            }
            onAlert(alert)
            count += 1
            feedReplyAt?.let { handledReplyAt = maxOf(handledReplyAt ?: it, it) }
        }
        // Advance only once the sweep handled its reply rows: a dispatch
        // that throws aborts before this, so the next sweep re-offers the
        // rows from the cursor (and the claim memory stops a retry from
        // notifying twice for the rows this sweep already claimed).
        if (handledReplyAt != null) {
            val previous = replyCursors[profile]
            replyCursors[profile] = if (previous == null) handledReplyAt else maxOf(previous, handledReplyAt)
        }
        return PollOutcome.Ok(count)
    }

    /**
     * Whether rings may be polled for [profile] this sweep: its call settings
     * say calls are enabled. `HermesCallsStatus.availability()` is not the
     * gate here: its `NotPaired` arm is the host's relay-pairing flag, false
     * for every Direct bot profile by construction (#141's `canEnableCalls`
     * already treats Direct-armed as paired, and this watcher only runs
     * Direct-armed), and its `WhenAskedOff` arm does not cover alert-kind
     * calls (approval/question/failed), which the host has already admitted
     * under the profile's per-kind settings before recording a ring. So the
     * gate is the one switch that stops every kind: `settings.enabled`.
     * Unwired ([callsStatus] null) keeps the pre-rings behavior: no gate.
     *
     * The same `/waiting` answer carries the replies feed: the host's
     * recent non-quiet turn decisions as top-level `replies` rows, asked
     * for with a per-profile `after=` cursor the way rings are (older
     * hosts answer none, and the sweep degrades to approvals, questions
     * and Pulse alone). Each reply row dispatches once as
     * `response.ready` through the same dedupe memory.
     */
    internal suspend fun ringsGateAllows(profile: String): Boolean {
        val provider = callsStatus ?: return true
        val status = try {
            provider(profile)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        return status?.settings?.enabled == true
    }

    /**
     * One `/calls/rings?after=` poll for [profile] (under [pollMutex], from
     * [pollOnce]): dispatches each still-ringing row as a `call.requested`
     * alert through [onAlert], and advances the profile's cursor only past
     * rows handled this sweep (a dispatch that throws stops the sweep short
     * of that row, so the next sweep offers it again). Settled rows are never
     * dispatched; they claim the call's id so a late relay copy of a call
     * settled elsewhere does not ring either.
     */
    internal suspend fun pollRings(profile: String): PollOutcome {
        val query = ringCursors[profile]?.let { cursor -> listOf("after" to cursor.toString()) } ?: emptyList()
        val response = try {
            dashboard.request("GET", RINGS_PATH, profile, query, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DashboardHttpException) {
            return if (e.status in UNSUPPORTED_HTTP_STATUSES) PollOutcome.Unsupported else PollOutcome.TransientError
        } catch (_: Throwable) {
            return PollOutcome.TransientError
        }

        val page = parseRingRows(response)
        var dispatched = 0
        var handledChanged: Double? = null
        for (row in page.rows) {
            if (row.state == "ringing") {
                val alert = ringAlert(row, profile)
                // Dispatch before claiming this sweep's own key: a throw leaves
                // the row unclaimed and the cursor short of it, so the next
                // sweep offers it again (PushNotifier's own call-id claim,
                // taken while handling, stops that retry ringing twice).
                try {
                    if (!memory.hasSeen(alert.id)) {
                        onAlert(alert)
                        dispatched += 1
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    break
                }
                memory.claim(alert.id)
            } else {
                memory.claim(callRingClaimKey(row.id))
            }
            handledChanged = maxOf(handledChanged ?: row.changedSeconds, row.changedSeconds)
        }
        // Advance only past handled rows. A quiet page advances nothing: taking
        // the host's `now` here would skip a row the host kept between reading
        // its rings and its clock (changed <= now, absent from this answer),
        // and a settled row changed before `now` would never be offered at all.
        // A failed dispatch likewise sets neither handledChanged nor a claim
        // for its row, so the cursor already stops short of it.
        if (handledChanged != null) {
            val previous = ringCursors[profile]
            ringCursors[profile] = if (previous == null) handledChanged else maxOf(previous, handledChanged)
        }
        return PollOutcome.Ok(dispatched)
    }

    internal suspend fun pollPulseFeed(): PollOutcome {
        val response = try {
            // Strictly root-scoped: "default" omits ?profile= in Connection.dashboardPluginRequest.
            dashboard.request("GET", PULSE_FEED_PATH, DEFAULT_PROFILE, emptyList(), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DashboardHttpException) {
            return if (e.status in UNSUPPORTED_HTTP_STATUSES) PollOutcome.Unsupported else PollOutcome.TransientError
        } catch (_: Throwable) {
            return PollOutcome.TransientError
        }

        var count = 0
        for (alert in parsePulseAlerts(response)) {
            if (!memory.claim(alert.id)) continue
            onAlert(alert)
            count += 1
        }
        return PollOutcome.Ok(count)
    }

    internal fun nextDelayMs(): Long {
        val shift = consecutiveFailures.coerceIn(0, MAX_BACKOFF_SHIFT)
        val scaled = pollIntervalMs shl shift
        return scaled.coerceAtMost(maxBackoffMs)
    }

    internal sealed interface PollOutcome {
        data class Ok(val dispatched: Int) : PollOutcome
        data object Unsupported : PollOutcome
        data object TransientError : PollOutcome
    }

    companion object {
        const val WAITING_PATH = "/api/plugins/conduit_push/waiting"
        const val RINGS_PATH = "/api/plugins/conduit_push/calls/rings"
        const val PULSE_FEED_PATH = "/api/plugins/conduit_push/pulse/feed"
        const val DEFAULT_PROFILE = "default"
        const val DEFAULT_POLL_INTERVAL_MS = 20_000L
        const val MAX_BACKOFF_MS = 5L * 60L * 1000L
        const val UNSUPPORTED_BACKOFF_MS = 10L * 60L * 1000L
        private const val MAX_BACKOFF_SHIFT = 4
        private val UNSUPPORTED_HTTP_STATUSES = setOf(404, 405, 501)
        /** The host's ring kinds (`calls_store.RING_KINDS`); a row naming any other kind is junk to this build. */
        private val RING_KINDS = setOf("done", "failed", "stopped", "approval", "question")
        /** The host's ring states (`calls_store.RING_STATES`). */
        private val RING_STATES = setOf("ringing", "answered", "declined", "missed")

        /**
         * The one dedupe key a call id rings under, on every path that can
         * deliver the same call (relay push, `/waiting`, rings feed): the
         * transports carry the same host call id, so whichever path claims it
         * first is the one that rings, and the others stand down.
         */
        fun callRingClaimKey(callId: String): String = "callring:$callId"

        /**
         * Parses `GET /api/plugins/conduit_push/calls/rings` (`store.rings`):
         * rows oldest change first, junk dropped (no usable id, an unknown
         * kind or state, or no place time). A row with no kind at all is
         * kept with a null kind, as the host keeps it (`HermesCallRequest`
         * rings a call whose kind the push didn't say). Pure for JVM tests.
         */
        fun parseRingRows(response: JsonObject): RingFeedPage {
            val nowSeconds = (response["now"] as? JsonPrimitive)?.doubleOrNull
            val rows = mutableListOf<RingFeedRow>()
            val rings = response["rings"] as? JsonArray ?: return RingFeedPage(emptyList(), nowSeconds)
            rings.forEach { element ->
                val row = element as? JsonObject ?: return@forEach
                val id = row.str("id") ?: return@forEach
                // The host's watch ids are 24 hex chars; HermesCallRequest
                // holds the pattern the relay path rings by, mirrored here so
                // a junk id never becomes a ring this path cannot show.
                if (!CALL_ID_PATTERN.matches(id)) return@forEach
                val kind = row.str("kind")
                if (kind != null && kind !in RING_KINDS) return@forEach
                val state = row.str("state") ?: return@forEach
                if (state !in RING_STATES) return@forEach
                val at = (row["at"] as? JsonPrimitive)?.doubleOrNull ?: return@forEach
                if (!at.isFinite() || at < 0.0) return@forEach
                val changed = ((row["changed"] as? JsonPrimitive)?.doubleOrNull ?: at)
                    .takeIf { it.isFinite() && it >= at } ?: at
                val sessions = (row["session_ids"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                    .filter { it.isNotEmpty() }
                rows += RingFeedRow(
                    id = id,
                    kindWire = kind,
                    title = row.str("title"),
                    reason = row.str("reason"),
                    sessionIds = sessions.take(4),
                    name = row.str("name"),
                    heading = row.str("heading"),
                    body = row.str("body"),
                    atSeconds = at,
                    changedSeconds = changed,
                    state = state,
                )
            }
            rows.sortWith(compareBy<RingFeedRow> { it.changedSeconds }.thenBy { it.atSeconds })
            return RingFeedPage(rows, nowSeconds)
        }

        /**
         * The `call.requested` alert one still-ringing feed row becomes: the
         * relay push's `call` object rebuilt from the row (the same fields
         * `IncomingCalls.ringFor` reads), carrying the row's `at` so the ring
         * plan can still call a late row missed instead of ringing it.
         */
        fun ringAlert(row: RingFeedRow, profile: String): DirectAlert {
            val call = buildJsonObject {
                put("id", row.id)
                row.kindWire?.let { put("kind", it) }
                row.title?.let { put("title", it) }
                put("session_ids", buildJsonArray { row.sessionIds.forEach { add(JsonPrimitive(it)) } })
                row.reason?.let { put("reason", it) }
            }
            val firstSession = row.sessionIds.firstOrNull()
            return DirectAlert(
                id = "ring:$profile:${row.id}",
                type = "call.requested",
                profile = profile,
                sessionId = firstSession,
                durableSessionId = firstSession,
                sessionTitle = row.title,
                title = row.heading?.takeIf { it.isNotEmpty() },
                body = row.body?.takeIf { it.isNotEmpty() } ?: row.reason,
                collapseId = "direct-ring-$profile-${row.id}",
                call = call,
                sentAtSeconds = row.atSeconds,
                profileName = row.name?.takeIf { it.isNotEmpty() },
            )
        }

        private val CALL_ID_PATTERN = Regex("^[A-Za-z0-9_-]{8,64}$")

        /**
         * Parses pending approvals, questions, calls, and replies from
         * `GET /api/plugins/conduit_push/waiting`. Pure function for JVM tests.
         */
        fun parseWaitingAlerts(response: JsonObject, profile: String): List<DirectAlert> {
            val alerts = mutableListOf<DirectAlert>()

            val waiting = response["waiting"] as? JsonArray
            waiting?.forEach { element ->
                val row = element as? JsonObject ?: return@forEach
                val id = row.scalarText("id") ?: return@forEach
                val callObj = row["call"] as? JsonObject
                val kind = row.str("kind")
                val type = when {
                    callObj != null || kind == "call" -> "call.requested"
                    kind == "approval" -> "approval.needed"
                    kind == "question" -> "input.needed"
                    // A workstream waiting on the user (its own row, with no
                    // wait in its chat) is input the user owes before work
                    // continues: the existing input-needed copy and channel,
                    // tapped through to its chat like a question's row.
                    kind == "workstream" -> "input.needed"
                    kind == "reply" || kind == "response" || kind == "response.ready" -> "response.ready"
                    else -> return@forEach
                }
                val sessionId = firstSessionId(row)
                val durableId = row.str("stored_session_id") ?: row.str("session_key")
                val title = row.str("title")
                val body = row.str("summary") ?: row.str("body") ?: row.str("text")
                alerts += DirectAlert(
                    id = "wait:$profile:$id",
                    type = type,
                    profile = row.str("profile") ?: profile,
                    sessionId = sessionId,
                    durableSessionId = durableId,
                    roomId = row.str("room"),
                    sessionTitle = row.str("session_title") ?: row.str("chat_title") ?: title,
                    title = title,
                    body = body,
                    collapseId = "direct-wait-$profile-$id",
                    decision = row["decision"] as? JsonObject,
                    call = callObj,
                )
            }

            val questions = response["questions"] as? JsonArray
            questions?.forEach { element ->
                val row = element as? JsonObject ?: return@forEach
                val id = row.scalarText("id") ?: return@forEach
                val status = row.str("status")
                if (status != null && status != "open") return@forEach
                val sessionId = firstSessionId(row)
                val chatTitle = row.str("chat_title") ?: row.str("session_title")
                alerts += DirectAlert(
                    id = "asked:$profile:$id",
                    type = "input.needed",
                    profile = row.str("profile") ?: profile,
                    sessionId = sessionId,
                    durableSessionId = row.str("stored_session_id") ?: row.str("session_key"),
                    sessionTitle = chatTitle,
                    title = chatTitle,
                    body = row.str("text") ?: row.str("summary"),
                    collapseId = "direct-asked-$profile-$id",
                )
            }

            val replies = response["replies"] as? JsonArray
            replies?.forEach { element ->
                val row = element as? JsonObject ?: return@forEach
                val id = row.scalarText("id") ?: row.scalarText("message_id") ?: return@forEach
                val sessionId = firstSessionId(row) ?: row.str("chat_id")
                val chatTitle = row.str("session_title") ?: row.str("chat_title") ?: row.str("place")
                alerts += DirectAlert(
                    id = "reply:$profile:$id",
                    type = "response.ready",
                    profile = row.str("profile") ?: profile,
                    sessionId = sessionId,
                    durableSessionId = row.str("stored_session_id") ?: row.str("session_key"),
                    sessionTitle = chatTitle,
                    title = row.str("headline") ?: row.str("title") ?: chatTitle,
                    body = row.str("body") ?: row.str("summary") ?: row.str("text"),
                    collapseId = "direct-reply-$profile-$id",
                    // The feed row's `at`: the next sweep's `after=` cursor
                    // (see pollWaiting); junk timestamps stay null.
                    sentAtSeconds = (row["at"] as? JsonPrimitive)?.doubleOrNull
                        ?.takeIf { it.isFinite() && it >= 0.0 },
                )
            }

            return alerts
        }

        /**
         * Parses unseen, active push-level Pulse cards from
         * `GET /api/plugins/conduit_push/pulse/feed`. Pure function for JVM tests.
         */
        fun parsePulseAlerts(response: JsonObject): List<DirectAlert> {
            val cards = response["cards"] as? JsonArray ?: return emptyList()
            val alerts = mutableListOf<DirectAlert>()
            cards.forEach { element ->
                val card = element as? JsonObject ?: return@forEach
                if (!card.isNullOrAbsent("done_at") || !card.isNullOrAbsent("dismissed_at")) return@forEach
                if (!card.isNullOrAbsent("seen_at")) return@forEach
                val level = card.str("level")
                if (level != null && level != "push") return@forEach
                val id = card.scalarText("id") ?: return@forEach
                val isPrivate = (card["private"] as? JsonPrimitive)?.booleanOrNull == true
                val kind = card.str("kind") ?: "card"
                val title = card.str("title") ?: card.str("subject") ?: tr("Pulse")
                val body = card.str("news") ?: card.str("quote") ?: card.str("why")
                alerts += DirectAlert(
                    id = "pulse:$id",
                    type = "pulse.$kind",
                    profile = card.str("profile"),
                    sessionId = card.str("chat_id") ?: card.str("session_id"),
                    durableSessionId = card.str("stored_session_id") ?: card.str("chat_id"),
                    sessionTitle = card.str("chat_title"),
                    title = title,
                    body = body,
                    collapseId = "direct-pulse-$id",
                    isPrivatePulse = isPrivate,
                )
            }
            return alerts
        }

        private fun firstSessionId(row: JsonObject): String? {
            val fromArray = (row["session_ids"] as? JsonArray)
                ?.firstOrNull()
                ?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                ?.takeIf { it.isNotEmpty() }
            return fromArray ?: row.str("stored_session_id") ?: row.str("session_id")
        }

        private fun JsonObject.str(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

        private fun JsonObject.scalarText(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

        private fun JsonObject.isNullOrAbsent(key: String): Boolean {
            val value = this[key] ?: return true
            return value is JsonNull
        }
    }
}
