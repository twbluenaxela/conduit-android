package app.conduit.android.push

import app.conduit.android.net.DashboardHttpException
import app.conduit.android.proto.HermesCallSettings
import app.conduit.android.proto.HermesCallsStatus
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class DirectHostPushWatcherTest {

    private fun json(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun `pollOnce parses waiting approvals, open questions, replies, and push-level pulse cards with deduplication`() = runBlocking {
        val waitingPayload = json(
            """
            {
              "waiting": [
                {
                  "id": "apr-1",
                  "kind": "approval",
                  "title": "Deploy script",
                  "summary": "Run ./deploy.sh prod",
                  "session_ids": ["sess-1"]
                },
                {
                  "id": "call-1",
                  "kind": "call",
                  "title": "Status check",
                  "call": {"kind": "done", "title": "Nightly build"},
                  "session_ids": ["sess-2"]
                },
                {
                  "id": "ignored-1",
                  "kind": "unknown_kind",
                  "title": "Skip me"
                }
              ],
              "questions": [
                {
                  "id": "q-open",
                  "status": "open",
                  "chat_title": "Release prep",
                  "text": "Which region first?",
                  "session_ids": ["sess-3"]
                },
                {
                  "id": "q-closed",
                  "status": "answered",
                  "chat_title": "Old chat",
                  "text": "Already handled"
                }
              ],
              "replies": [
                {
                  "id": "rep-1",
                  "session_id": "sess-4",
                  "session_title": "Architecture",
                  "body": "Here is the summary."
                }
              ]
            }
            """.trimIndent(),
        )
        val pulsePayload = json(
            """
            {
              "cards": [
                {
                  "id": 101,
                  "kind": "noticed",
                  "level": "push",
                  "title": "Build turned green",
                  "news": "CI passed on main.",
                  "chat_id": "pulse-chat-1"
                },
                {
                  "id": 102,
                  "kind": "noticed",
                  "level": "quiet",
                  "title": "Low priority",
                  "news": "Should not notify."
                },
                {
                  "id": 103,
                  "kind": "brief",
                  "level": "push",
                  "seen_at": "2026-12-10T08:00:00Z",
                  "title": "Already seen"
                },
                {
                  "id": 104,
                  "kind": "followup",
                  "level": "push",
                  "private": true,
                  "title": "Private reminder",
                  "why": "Secret personal info"
                }
              ]
            }
            """.trimIndent(),
        )

        val requests = mutableListOf<Pair<String, String>>()
        val dashboard = DashboardRequest { _, path, profile, _, _ ->
            requests += path to profile
            when (path) {
                DirectHostPushWatcher.WAITING_PATH -> waitingPayload
                DirectHostPushWatcher.PULSE_FEED_PATH -> pulsePayload
                else -> JsonObject(emptyMap())
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val memory = DirectPollMemory(InMemoryPushStore())
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "work" },
            isSignedIn = { true },
            memory = memory,
            onAlert = { announced += it },
        )

        val firstCount = watcher.pollOnce()
        assertEquals(6, firstCount)
        assertEquals(6, announced.size)

        // Waiting and rings are profile-scoped ("work" here), pulse feed is
        // strictly root-scoped ("default").
        assertEquals(
            listOf(
                DirectHostPushWatcher.WAITING_PATH to "work",
                DirectHostPushWatcher.RINGS_PATH to "work",
                DirectHostPushWatcher.PULSE_FEED_PATH to "default",
            ),
            requests,
        )

        assertEquals("approval.needed", announced[0].type)
        assertEquals("sess-1", announced[0].sessionId)
        assertEquals("call.requested", announced[1].type)
        assertEquals("input.needed", announced[2].type)
        assertEquals("Which region first?", announced[2].body)
        assertEquals("response.ready", announced[3].type)
        assertEquals("pulse.noticed", announced[4].type)
        assertEquals("Build turned green", announced[4].title)
        assertEquals("pulse.followup", announced[5].type)
        assertTrue(announced[5].isPrivatePulse)

        // Second sweep produces zero duplicate notifications.
        val secondCount = watcher.pollOnce()
        assertEquals(0, secondCount)
        assertEquals(6, announced.size)
    }

    @Test
    fun `404 endpoint backs off quietly while remaining endpoint keeps polling`() = runBlocking {
        var nowMs = 1_000L
        var waitingCalls = 0
        var pulseCalls = 0
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.WAITING_PATH -> {
                    waitingCalls += 1
                    throw DashboardHttpException(404, "Not found")
                }
                DirectHostPushWatcher.PULSE_FEED_PATH -> {
                    pulseCalls += 1
                    json("""{"cards":[]}""")
                }
                else -> JsonObject(emptyMap())
            }
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = {},
            unsupportedBackoffMs = 60_000L,
            clock = { nowMs },
        )

        assertEquals(0, watcher.pollOnce())
        assertEquals(1, waitingCalls)
        assertEquals(1, pulseCalls)

        // Within backoff window: waiting endpoint is skipped without spamming.
        nowMs += 10_000L
        assertEquals(0, watcher.pollOnce())
        assertEquals(1, waitingCalls)
        assertEquals(2, pulseCalls)

        // After backoff expires: waiting endpoint is retried once.
        nowMs += 60_000L
        assertEquals(0, watcher.pollOnce())
        assertEquals(2, waitingCalls)
        assertEquals(3, pulseCalls)
    }

    @Test
    fun `transient network failures apply exponential backoff and reset on recovery`() = runBlocking {
        var shouldFail = true
        val dashboard = DashboardRequest { _, _, _, _, _ ->
            if (shouldFail) throw IOException("offline")
            JsonObject(emptyMap())
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = {},
            pollIntervalMs = 10_000L,
            maxBackoffMs = 80_000L,
        )

        assertEquals(10_000L, watcher.nextDelayMs())
        watcher.pollOnce()
        assertEquals(20_000L, watcher.nextDelayMs())
        watcher.pollOnce()
        assertEquals(40_000L, watcher.nextDelayMs())
        watcher.pollOnce()
        assertEquals(80_000L, watcher.nextDelayMs())
        watcher.pollOnce()
        assertEquals(80_000L, watcher.nextDelayMs())

        shouldFail = false
        watcher.pollOnce()
        assertEquals(10_000L, watcher.nextDelayMs())
    }

    @Test
    fun `formatDirectAlert honors Generic, ChatNames, and Previews lock-screen privacy`() {
        val alert = DirectAlert(
            id = "wait:work:1",
            type = "approval.needed",
            profile = "work",
            sessionId = "s-1",
            sessionTitle = "Deploy DB",
            title = "Deploy DB",
            body = "rm -rf /tmp/old",
        )

        val generic = PushNotifier.formatDirectAlert(alert, NotificationDetail.Generic)
        assertEquals("Approval needed", generic.title)
        assertNull(generic.subtitle)
        assertFalse(generic.body.orEmpty().contains("rm -rf"))
        assertFalse(generic.title.orEmpty().contains("Deploy DB"))

        val chatNames = PushNotifier.formatDirectAlert(alert, NotificationDetail.ChatNames)
        assertTrue(chatNames.title.orEmpty().contains("Deploy DB"))
        assertEquals("Work", chatNames.subtitle)
        assertFalse(chatNames.body.orEmpty().contains("rm -rf"))

        val previews = PushNotifier.formatDirectAlert(alert, NotificationDetail.Previews)
        assertTrue(previews.title.orEmpty().contains("Deploy DB"))
        assertEquals("rm -rf /tmp/old", previews.body)

        // Private Pulse card never leaks title or body even in Previews mode (including generic pulse.card).
        val privatePulse = DirectAlert(
            id = "pulse:5",
            type = "pulse.card",
            profile = "default",
            sessionId = null,
            title = "Secret birthday gift",
            body = "Sensitive lab result",
            isPrivatePulse = true,
        )
        val formattedPulse = PushNotifier.formatDirectAlert(privatePulse, NotificationDetail.Previews)
        assertEquals("Pulse", formattedPulse.title)
        assertFalse(formattedPulse.title.orEmpty().contains("Secret"))
        assertEquals("Pulse has something for you.", formattedPulse.body)
        assertFalse(formattedPulse.body.orEmpty().contains("Sensitive"))
    }

    // --- Rings feed (Direct bot-profile calls) ---

    private fun ringRow(
        id: String,
        kind: String?,
        at: Double,
        changed: Double = at,
        state: String = "ringing",
        title: String = "Nightly build",
        reason: String = "Build finished",
        sessions: List<String> = listOf("sess-9"),
        name: String = "Cortana",
        heading: String = "Cortana wants to talk",
        body: String = "Build finished.",
    ): String {
        val kindJson = kind?.let { "\"kind\":\"$it\"," } ?: ""
        val sessionsJson = sessions.joinToString(",") { "\"$it\"" }
        return """{"id":"$id",$kindJson"title":"$title","reason":"$reason","session_ids":[$sessionsJson],""" +
            """"name":"$name","heading":"$heading","body":"$body","at":$at,"changed":$changed,"state":"$state"}"""
    }

    /** A fake host rings feed: rows with `changed > after`, like `store.rings`. */
    private class RingFeedFake(var rows: List<String>, var now: Double) {
        val afters = mutableListOf<Double?>()
        fun answer(query: List<Pair<String, String>>): JsonObject {
            val after = query.firstOrNull { it.first == "after" }?.second?.toDoubleOrNull()
            afters += after
            val kept = rows.filter { row ->
                if (after == null) return@filter true
                val marker = "\"changed\":"
                val at = row.indexOf(marker)
                val changed = if (at < 0) 0.0 else row.drop(at + marker.length)
                    .takeWhile { it.isDigit() || it == '.' || it == 'e' || it == 'E' || it == '+' || it == '-' }
                    .toDoubleOrNull() ?: 0.0
                changed > after
            }
            return Json.parseToJsonElement("""{"rings":[${kept.joinToString(",")}],"now":$now,"paired":false}""").jsonObject
        }
    }

    @Test
    fun `parseRingRows keeps valid ringing and settled rows and drops junk`() {
        val page = DirectHostPushWatcher.parseRingRows(
            json(
                """
                {"now": 1800000100.0, "paired": false, "rings": [
                  ${ringRow("b2c3d4e5f6a7b8c9d0e1f2a3", "approval", 1800000005.0)},
                  ${ringRow("a1b2c3d4e5f6a7b8c9d0e1f2", "done", 1800000000.0)},
                  ${ringRow("c3d4e5f6a7b8c9d0e1f2a3b4", null, 1800000002.0, state = "answered")},
                  {"kind":"done","at":1800000001.0,"state":"ringing"},
                  {"id":"x","kind":"done","at":1800000001.0,"state":"ringing"},
                  ${ringRow("d4e5f6a7b8c9d0e1f2a3b4c5", "bogus-kind", 1800000003.0)},
                  ${ringRow("e5f6a7b8c9d0e1f2a3b4c5d6", "done", 1800000004.0, state = "maybe")},
                  {"id":"f6a7b8c9d0e1f2a3b4c5d6e7","kind":"done","state":"ringing"},
                  42,
                  "junk"
                ]}
                """.trimIndent(),
            ),
        )

        assertEquals(1800000100.0, page.nowSeconds)
        // Oldest change first, whatever the host's order was.
        assertEquals(
            listOf("a1b2c3d4e5f6a7b8c9d0e1f2", "c3d4e5f6a7b8c9d0e1f2a3b4", "b2c3d4e5f6a7b8c9d0e1f2a3"),
            page.rows.map { it.id },
        )
        val settled = page.rows[1]
        assertEquals("answered", settled.state)
        assertNull(settled.kindWire)

        // The still-ringing row becomes the relay path's call object.
        val alert = DirectHostPushWatcher.ringAlert(page.rows[0], "conduit-chan")
        assertEquals("call.requested", alert.type)
        assertEquals("conduit-chan", alert.profile)
        assertEquals("sess-9", alert.sessionId)
        assertEquals("Cortana", alert.profileName)
        assertEquals(1800000000.0, alert.sentAtSeconds)
        val call = alert.call ?: error("no call object")
        assertEquals("a1b2c3d4e5f6a7b8c9d0e1f2", call["id"]!!.jsonPrimitive.content)
        assertEquals("done", call["kind"]!!.jsonPrimitive.content)
        assertEquals("Nightly build", call["title"]!!.jsonPrimitive.content)
    }

    @Test
    fun `pollOnce rings bot-profile calls from the feed once and advances the cursor past handled rows`() = runBlocking {
        val feed = RingFeedFake(
            rows = listOf(
                ringRow("a1b2c3d4e5f6a7b8c9d0e1f2", "done", 1800000000.0),
                ringRow("b2c3d4e5f6a7b8c9d0e1f2a3", "approval", 1800000005.0, title = "", reason = "Approve deploy?"),
            ),
            now = 1800000100.0,
        )
        val dashboard = DashboardRequest { _, path, profile, query, _ ->
            when (path) {
                DirectHostPushWatcher.RINGS_PATH -> {
                    assertEquals("conduit-chan", profile)
                    feed.answer(query)
                }
                else -> json("""{"waiting":[],"questions":[],"replies":[],"cards":[]}""")
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "conduit-chan" },
            isSignedIn = { true },
            memory = DirectPollMemory(InMemoryPushStore()),
            onAlert = { announced += it },
            callsStatus = { HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = true)) },
        )

        // First sweep has no cursor; both ringing rows dispatch as calls.
        assertEquals(2, watcher.pollOnce())
        assertEquals(listOf(null), feed.afters)
        assertEquals(listOf("call.requested", "call.requested"), announced.map { it.type })
        assertEquals(1800000000.0, announced[0].sentAtSeconds)
        assertEquals("conduit-chan", announced[1].profile)

        // Second sweep passes the newest handled row's changed time and the
        // host answers nothing new: no re-ring.
        assertEquals(0, watcher.pollOnce())
        assertEquals(1800000005.0, feed.afters[1])

        // The first call settles elsewhere: offered again as settled, claimed
        // under the shared call-id key, never dispatched, cursor moves past it.
        feed.rows = listOf(
            ringRow("a1b2c3d4e5f6a7b8c9d0e1f2", "done", 1800000000.0, changed = 1800000030.0, state = "answered"),
        )
        assertEquals(0, watcher.pollOnce())
        assertEquals(2, announced.size)
        assertEquals(0, watcher.pollOnce())
        assertEquals(1800000030.0, feed.afters.last())
    }

    @Test
    fun `pollOnce does not poll rings while calls are disabled for the profile`() = runBlocking {
        var enabled = false
        var ringsCalls = 0
        var waitingCalls = 0
        val dashboard = DashboardRequest { _, path, _, query, _ ->
            when (path) {
                DirectHostPushWatcher.RINGS_PATH -> {
                    ringsCalls += 1
                    RingFeedFake(listOf(ringRow("a1b2c3d4e5f6a7b8c9d0e1f2", "done", 1800000000.0)), 1800000100.0).answer(query)
                }
                DirectHostPushWatcher.WAITING_PATH -> {
                    waitingCalls += 1
                    json("""{"waiting":[]}""")
                }
                else -> json("""{"cards":[]}""")
            }
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "conduit-chan" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = {},
            callsStatus = { HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = enabled)) },
        )

        // Calls off (and host-unpaired, the bot shape): rings never polled,
        // the rest of the sweep still runs.
        assertEquals(0, watcher.pollOnce())
        assertEquals(0, ringsCalls)
        assertEquals(1, waitingCalls)

        // Calls on for the same host-unpaired profile: rings poll and ring.
        enabled = true
        val announced = mutableListOf<DirectAlert>()
        val watcher2 = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "conduit-chan" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = { announced += it },
            callsStatus = { HermesCallsStatus(paired = false, settings = HermesCallSettings(enabled = true)) },
        )
        assertEquals(1, watcher2.pollOnce())
        assertEquals(1, ringsCalls)
        assertEquals(1, announced.size)
    }

    @Test
    fun `rings 404 backs off quietly while the rest of the sweep keeps polling`() = runBlocking {
        var nowMs = 1_000L
        var ringsCalls = 0
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.RINGS_PATH -> {
                    ringsCalls += 1
                    throw DashboardHttpException(404, "Not found")
                }
                else -> json("""{"waiting":[],"cards":[]}""")
            }
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = {},
            unsupportedBackoffMs = 60_000L,
            clock = { nowMs },
        )

        assertEquals(0, watcher.pollOnce())
        assertEquals(1, ringsCalls)

        nowMs += 10_000L
        assertEquals(0, watcher.pollOnce())
        assertEquals(1, ringsCalls)

        nowMs += 60_000L
        assertEquals(0, watcher.pollOnce())
        assertEquals(2, ringsCalls)
    }

    @Test
    fun `a failed ring dispatch leaves the cursor short of that row for the next sweep`() = runBlocking {
        val feed = RingFeedFake(
            rows = listOf(
                ringRow("a1b2c3d4e5f6a7b8c9d0e1f2", "done", 1800000000.0),
                ringRow("b2c3d4e5f6a7b8c9d0e1f2a3", "done", 1800000005.0),
            ),
            now = 1800000100.0,
        )
        var failSecond = true
        val announced = mutableListOf<DirectAlert>()
        val dashboard = DashboardRequest { _, path, _, query, _ ->
            if (path == DirectHostPushWatcher.RINGS_PATH) feed.answer(query) else json("""{"waiting":[],"cards":[]}""")
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "conduit-chan" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = { alert ->
                // Full row-2 id as suffix: row 1's id contains "b2c3d4e5" as a
                // substring, so a substring check would fail row 1 instead.
                if (failSecond && alert.id.endsWith("b2c3d4e5f6a7b8c9d0e1f2a3")) throw IOException("handler down")
                announced += alert
            },
        )

        // First sweep rings row 1, fails on row 2: cursor stops at row 1.
        assertEquals(1, watcher.pollOnce())
        assertEquals(1, announced.size)

        // Next sweep re-offers row 2 (after=row1.changed) and rings it once.
        failSecond = false
        assertEquals(1, watcher.pollOnce())
        assertEquals(1800000000.0, feed.afters[1])
        assertEquals(2, announced.size)
        assertTrue(announced[1].id.endsWith("b2c3d4e5f6a7b8c9d0e1f2a3"))
    }

    // --- Workstream waits and the replies feed (#144) ---

    @Test
    fun `parseWaitingAlerts turns a workstream wait into an input alert and carries reply timestamps`() {
        val alerts = DirectHostPushWatcher.parseWaitingAlerts(
            json(
                """
                {"waiting": [
                  {"id": "work-w2", "kind": "workstream", "reason": "interrupted", "work": "w2",
                   "session_ids": ["ws-2"], "title": "Tidy the docs", "summary": "Hermes restarted mid-turn"},
                  {"id": "work-w5", "kind": "workstream", "reason": "screen", "work": "w5",
                   "session_ids": ["ws-5"], "title": "Sign in", "summary": "Sign in to the bank"},
                  {"id": "bogus-1", "kind": "unknown_kind", "title": "Skip me"}
                ],
                "replies": [
                  {"id": "sess-4-1734000000000", "kind": "reply", "session_id": "sess-4",
                   "session_ids": ["sess-4"], "session_title": "Architecture", "at": 1734000000.0},
                  {"id": "sess-5-1734000005000", "session_id": "sess-5", "at": "soon"},
                  {"session_id": "sess-6", "at": 1734000010.0}
                ]}
                """.trimIndent(),
            ),
            "work",
        )

        // Both workstream waits notify as input needed; the unknown kind is junk.
        assertEquals(listOf("input.needed", "input.needed", "response.ready", "response.ready"), alerts.map { it.type })
        assertEquals("ws-2", alerts[0].sessionId)
        assertEquals("Tidy the docs", alerts[0].sessionTitle)
        assertEquals("Hermes restarted mid-turn", alerts[0].body)
        assertEquals("ws-5", alerts[1].sessionId)

        // It renders as work that needs the user's response, on either privacy level.
        val generic = PushNotifier.formatDirectAlert(alerts[0], NotificationDetail.Generic)
        assertEquals("Input needed", generic.title)
        assertTrue(generic.body.orEmpty().contains("needs your response"))
        val previews = PushNotifier.formatDirectAlert(alerts[0], NotificationDetail.Previews)
        assertTrue(previews.title.orEmpty().contains("Tidy the docs"))
        assertEquals("Hermes restarted mid-turn", previews.body)

        // Reply rows keep their `at` for the feed cursor; a junk timestamp
        // stays null, and a row with no id at all is dropped.
        assertEquals(1734000000.0, alerts[2].sentAtSeconds)
        assertNull(alerts[3].sentAtSeconds)
    }

    /** A fake host replies feed: rows with `at > after`, like the plugin's. */
    private class ReplyFeedFake(var rows: List<String>) {
        val afters = mutableListOf<Double?>()
        fun answer(query: List<Pair<String, String>>): JsonObject {
            val after = query.firstOrNull { it.first == "after" }?.second?.toDoubleOrNull()
            afters += after
            val kept = rows.filter { row ->
                if (after == null) return@filter true
                val marker = "\"at\":"
                val at = row.indexOf(marker)
                val stamp = if (at < 0) 0.0 else row.drop(at + marker.length)
                    .takeWhile { it.isDigit() || it == '.' || it == 'e' || it == 'E' || it == '+' || it == '-' }
                    .toDoubleOrNull() ?: 0.0
                stamp > after
            }
            return Json.parseToJsonElement("""{"waiting":[],"replies":[${kept.joinToString(",")}],"now":1734001000.0}""").jsonObject
        }
    }

    private fun replyRow(id: String, session: String, at: Double, title: String = "Architecture"): String =
        """{"id":"$id","kind":"reply","session_id":"$session","session_ids":["$session"],""" +
            """"session_title":"$title","at":$at}"""

    @Test
    fun `pollOnce dispatches replies feed rows once and advances the after cursor`() = runBlocking {
        val feed = ReplyFeedFake(
            rows = listOf(
                replyRow("sess-4-1000000", "sess-4", 1000.0),
                replyRow("sess-5-1005000", "sess-5", 1005.0, title = "Release prep"),
            ),
        )
        val dashboard = DashboardRequest { _, path, _, query, _ ->
            if (path == DirectHostPushWatcher.WAITING_PATH) feed.answer(query) else json("""{"rings":[],"cards":[]}""")
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(InMemoryPushStore()),
            onAlert = { announced += it },
        )

        // First sweep has no cursor; both rows dispatch as response.ready.
        assertEquals(2, watcher.pollOnce())
        assertEquals(listOf(null), feed.afters)
        assertEquals(listOf("response.ready", "response.ready"), announced.map { it.type })
        assertEquals("Architecture", announced[0].sessionTitle)
        assertEquals(1000.0, announced[0].sentAtSeconds)

        // Second sweep passes the newest handled row's `at`; nothing new comes back.
        assertEquals(0, watcher.pollOnce())
        assertEquals(1005.0, feed.afters[1])

        // A later reply is offered after the cursor and dispatches once.
        feed.rows = feed.rows + replyRow("sess-4-1010000", "sess-4", 1010.0)
        assertEquals(1, watcher.pollOnce())
        assertEquals(1005.0, feed.afters[2])
        assertEquals(3, announced.size)
        assertEquals(0, watcher.pollOnce())
        assertEquals(1010.0, feed.afters[3])
    }

    @Test
    fun `pollOnce does not ask for or dispatch replies while reply notifications are off`() = runBlocking {
        var enabled = false
        val feed = ReplyFeedFake(rows = listOf(replyRow("sess-4-1000000", "sess-4", 1000.0)))
        val dashboard = DashboardRequest { _, path, _, query, _ ->
            if (path == DirectHostPushWatcher.WAITING_PATH) feed.answer(query) else json("""{"rings":[],"cards":[]}""")
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(InMemoryPushStore()),
            onAlert = { announced += it },
            notificationsEnabled = { enabled },
        )

        // Gate off: no cursor is sent, the offered row is neither claimed nor dispatched.
        assertEquals(0, watcher.pollOnce())
        assertEquals(listOf(null), feed.afters)
        assertEquals(0, announced.size)

        // Gate on: the same row (still within the host's TTL) now dispatches,
        // and the cursor follows it from the next sweep.
        enabled = true
        assertEquals(1, watcher.pollOnce())
        assertEquals(1, announced.size)
        assertEquals("response.ready", announced[0].type)
        assertEquals(0, watcher.pollOnce())
        assertEquals(1000.0, feed.afters.last())
    }

    @Test
    fun `an older host without a replies feed still notifies workstream waits and never sets a cursor`() = runBlocking {
        val afters = mutableListOf<List<Pair<String, String>>>()
        val dashboard = DashboardRequest { _, path, _, query, _ ->
            when (path) {
                DirectHostPushWatcher.WAITING_PATH -> {
                    afters += query
                    // The pre-feed shape: no `replies` key, no `now`.
                    json(
                        """{"waiting": [{"id": "work-w2", "kind": "workstream", "reason": "needs_you",
                           "work": "w2", "session_ids": ["ws-2"], "title": "Tidy the docs", "summary": ""}]}""",
                    )
                }
                else -> json("""{"rings":[],"cards":[]}""")
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(InMemoryPushStore()),
            onAlert = { announced += it },
        )

        assertEquals(1, watcher.pollOnce())
        assertEquals("input.needed", announced[0].type)
        assertEquals(0, watcher.pollOnce())
        assertEquals(1, announced.size)
        // No replies ever arrived, so no sweep invents an `after=` cursor.
        assertTrue(afters.all { it.isEmpty() })
    }
}
