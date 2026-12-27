package com.yugahashimoto.andcode.feature.room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Web-member blockers from the PR28 review, section A:
 * (1) no fetch hook / network capture and no packet or stream text left
 * on `window` — the bridge is DOM-only as its contract states;
 * (2) every injected script re-checks https + the exact chat host inside
 * the page, presets are narrowed to the chat host, and the URL parser
 * rejects userinfo, non-443 ports, and plain http;
 * (3) sending is two-phase: one click dispatches, repeated Kotlin polls
 * confirm under a deadline, and the baseline lives in Kotlin — never on
 * `window`, where navigation destroyed it. A bare URL change is not
 * evidence, a navigated page must re-prove our sent message before any
 * reply is imported, and an unconfirmed dispatch fails loudly instead
 * of being retried into a double send;
 * (4) every turn appends a unique `[sod-turn:<uuid>]` marker to the
 * packet actually typed (visible in the service conversation) and
 * matching is on that marker, never a static first-line snippet — a
 * slow-rendering second turn must not anchor on, confirm from, or
 * import the previous reply, and an older, longer conversation the
 * owner navigates to while waiting (zero marker matches, however many
 * blocks it has) must pend and then fail, never import its reply. A
 * marker already present before sending refuses the send outright, a
 * cleared composer alone never confirms anything, and all turn state
 * is keyed by member id, so two members sharing one preset never share
 * or clear each other's tracker.
 *
 * Script assertions are on the generated script text (there is no JS
 * engine in unit tests); the parser, allowlist, and tracker assertions
 * execute the real Kotlin code.
 */
private const val MEMBER = "member-1"
private const val SECOND_MEMBER = "member-2"

/** Shared dispatch/poll plumbing for the web-bridge test classes below. */
open class WebBridgeFixture {
    /** One poll observation's fields, grouped for [poll]. */
    data class PollArgs(
        val preset: WebPreset = WebPresets.GLM,
        val memberId: String = MEMBER,
        val href: String = "https://chat.z.ai/",
        val composerCleared: Boolean = false,
        val userCount: Int = 1,
        val assistantCount: Int = 2,
        val matchedCount: Int = 0,
        val candidateAnchored: Boolean = false,
        val generating: Boolean = false,
        val text: String = "",
    )

    @Before
    fun clearTurns() {
        // A probe outcome clears any turn a previous test armed, per member.
        listOf(MEMBER, SECOND_MEMBER).forEach { memberId ->
            outcome("{\"status\":\"ready\",\"preset\":\"glm\",\"member\":\"$memberId\"}", memberId)
        }
    }

    protected fun allScripts(
        preset: WebPreset,
        memberId: String = MEMBER,
    ): List<String> =
        listOf(
            RoomWebBridge.probeScript(preset, memberId),
            RoomWebBridge.sendScript(preset, memberId, "room packet"),
            RoomWebBridge.pollScript(preset, memberId),
        )

    /** Wraps [json] the way evaluateJavascript hands a string result back. */
    protected fun outcome(
        json: String,
        memberId: String = MEMBER,
    ): WebBridgeOutcome =
        RoomWebBridge.parseOutcome(
            memberId,
            "\"" + json.replace("\\", "\\\\").replace("\"", "\\\"") + "\"",
        )

    /** Unique turn marker from each member's latest send script. */
    protected val markers = mutableMapOf<String, String>()

    /** Extracts the `[sod-turn:<uuid>]` marker a send script will type. */
    protected fun markerOf(script: String): String =
        Regex("""\[sod-turn:[0-9a-fA-F-]{36}\]""").find(script)?.value
            ?: error("send script carries no unique turn marker")

    /** Runs phase one for [memberId]/[preset] and feeds the dispatched answer back. */
    protected fun dispatch(
        preset: WebPreset = WebPresets.GLM,
        memberId: String = MEMBER,
        evidence: String = "",
        baseline: Int = 2,
        userBaseline: Int = 1,
        matchedCountBefore: Int = 0,
        hrefBefore: String = "https://chat.z.ai/",
        href: String = hrefBefore,
        packet: String = "room packet line one\nmore packet text",
    ): WebBridgeOutcome {
        markers[memberId] = markerOf(RoomWebBridge.sendScript(preset, memberId, packet))
        return outcome(
            "{\"status\":\"dispatched\",\"preset\":\"${preset.id}\",\"member\":\"$memberId\"," +
                "\"via\":\"button\",\"evidence\":\"$evidence\",\"baseline\":$baseline," +
                "\"userBaseline\":$userBaseline,\"matchedCountBefore\":$matchedCountBefore," +
                "\"hrefBefore\":\"$hrefBefore\",\"href\":\"$href\"}",
            memberId,
        )
    }

    /** Feeds one poll observation through the tracker. */
    protected fun poll(args: PollArgs = PollArgs()): WebBridgeOutcome =
        outcome(
            "{\"status\":\"poll\",\"preset\":\"${args.preset.id}\",\"member\":\"${args.memberId}\"," +
                "\"href\":\"${args.href}\",\"composerCleared\":${args.composerCleared}," +
                "\"userCount\":${args.userCount},\"assistantCount\":${args.assistantCount}," +
                "\"matchedCount\":${args.matchedCount},\"candidateAnchored\":${args.candidateAnchored}," +
                "\"generating\":${args.generating},\"text\":\"${args.text}\"}",
            args.memberId,
        )

    protected fun tracker(
        dispatchedAt: Long,
        initiallyConfirmed: Boolean = false,
        initiallyNavigated: Boolean = false,
    ): WebTurnTracker =
        WebTurnTracker(
            memberId = MEMBER,
            presetId = WebPresets.GLM.id,
            baseline =
                WebTurnBaseline(
                    assistantBaseline = 2,
                    userBaseline = 1,
                    matchedCountBefore = 0,
                    hrefBefore = "https://chat.z.ai/",
                    turnMarker = "[sod-turn:test-turn]",
                ),
            dispatchedAtMillis = dispatchedAt,
            initiallyConfirmed = initiallyConfirmed,
            initiallyNavigated = initiallyNavigated,
        )

    protected fun observation(
        href: String = "https://chat.z.ai/",
        composerCleared: Boolean = false,
        userCount: Int = 1,
        assistantCount: Int = 2,
        matchedCount: Int = 0,
        candidateAnchored: Boolean = false,
        generating: Boolean = false,
        candidateText: String = "",
    ): WebPollObservation =
        WebPollObservation(
            href = href,
            composerCleared = composerCleared,
            userCount = userCount,
            assistantCount = assistantCount,
            matchedCount = matchedCount,
            candidateAnchored = candidateAnchored,
            generating = generating,
            candidateText = candidateText,
        )
}

class RoomWebBridgeSecurityTest : WebBridgeFixture() {
    @Test
    fun `no fetch hook, no stream capture, no packet on window`() {
        WebPresets.ALL.forEach { preset ->
            allScripts(preset).forEach { script ->
                // The hook is deleted, not narrowed: nothing wraps fetch,
                // clones a response, or accumulates streamed text.
                assertFalse(script.contains("window.fetch"))
                assertFalse(script.contains("installStreamHook"))
                assertFalse(script.contains("text/event-stream"))
                assertFalse(script.contains("getReader"))
                assertFalse(script.contains("__sodStreamText ="))
                assertFalse(script.contains("__sodStreamText +="))
                assertFalse(script.contains("__sodStreamDone ="))
                // The packet is a script-local variable, never on window
                // where page scripts could read it after the turn.
                assertFalse(script.contains("__sodPacket ="))
                // The baseline is Kotlin state now, never window state
                // that navigation would destroy.
                assertFalse(script.contains("__sodBaseline ="))
                // Legacy state from an older bridge is actively cleared.
                assertTrue(script.contains("delete window.__sodPacket"))
                assertTrue(script.contains("delete window.__sodStreamText"))
                assertTrue(script.contains("delete window.__sodBaseline"))
            }
        }
    }

    @Test
    fun `every script checks https and the exact chat host inside the page`() {
        WebPresets.ALL.forEach { preset ->
            allScripts(preset).forEach { script ->
                assertTrue(script.contains("location.protocol === 'https:'"))
                assertTrue(script.contains("location.hostname"))
                assertTrue(script.contains("location.username"))
                assertTrue(script.contains("location.port === '443'"))
                preset.allowedHosts.forEach { host ->
                    assertTrue(script.contains(RoomWebBridge.jsString(host)))
                }
            }
        }
        // The GLM script carries chat.z.ai only, not the parent domain.
        allScripts(WebPresets.GLM).forEach { script ->
            assertFalse(script.contains("\"z.ai\""))
        }
        allScripts(WebPresets.CHATGPT).forEach { script ->
            assertFalse(script.contains("chat.openai.com"))
        }
    }

    @Test
    fun `presets are narrowed to the exact chat host`() {
        assertEquals(setOf("chat.z.ai"), WebPresets.GLM.allowedHosts)
        assertEquals(setOf("chat.qwen.ai"), WebPresets.QWEN.allowedHosts)
        assertEquals(setOf("chat.deepseek.com"), WebPresets.DEEPSEEK.allowedHosts)
        assertEquals(setOf("www.kimi.com"), WebPresets.KIMI.allowedHosts)
        assertEquals(setOf("claude.ai"), WebPresets.CLAUDE.allowedHosts)
        assertEquals(setOf("chatgpt.com"), WebPresets.CHATGPT.allowedHosts)

        // Parent domains, sibling hosts, and subdomains are all refused:
        // the bridge runs on the chat page or not at all.
        assertFalse(WebPresets.GLM.allowsUrl("https://z.ai/"))
        assertFalse(WebPresets.GLM.allowsUrl("https://api.chat.z.ai/"))
        assertFalse(WebPresets.QWEN.allowsUrl("https://qwen.ai/"))
        assertFalse(WebPresets.DEEPSEEK.allowsUrl("https://deepseek.com/"))
        assertFalse(WebPresets.KIMI.allowsUrl("https://kimi.com/"))
        assertFalse(WebPresets.KIMI.allowsUrl("https://kimi.ai/"))
        assertFalse(WebPresets.KIMI.allowsUrl("https://www.moonshot.cn/"))
        assertFalse(WebPresets.CLAUDE.allowsUrl("https://api.claude.ai/"))
        assertFalse(WebPresets.CHATGPT.allowsUrl("https://chat.openai.com/"))
        WebPresets.ALL.forEach { preset ->
            assertTrue(preset.allowsUrl(preset.startUrl))
        }
    }

    @Test
    fun `url parser rejects http, userinfo, and non-443 ports`() {
        val glm = WebPresets.GLM
        assertTrue(glm.allowsUrl("https://chat.z.ai/c/123"))
        assertTrue(glm.allowsUrl("https://chat.z.ai:443/c/123"))
        assertTrue(glm.allowsUrl("https://CHAT.Z.AI/c/123"))
        // Plain http never carries the packet.
        assertFalse(glm.allowsUrl("http://chat.z.ai/c/123"))
        // Userinfo tricks: the real host is after the @, or credentials
        // ride in the authority — both rejected outright.
        assertFalse(glm.allowsUrl("https://chat.z.ai@evil.example/"))
        assertFalse(glm.allowsUrl("https://user@chat.z.ai/"))
        assertFalse(glm.allowsUrl("https://user:pass@chat.z.ai/"))
        // Only the https default port is the chat page.
        assertFalse(glm.allowsUrl("https://chat.z.ai:8443/"))
        assertFalse(glm.allowsUrl("https://chat.z.ai:80/"))
        assertFalse(glm.allowsUrl("https://chat.z.ai:/"))
        assertFalse(glm.allowsUrl("https://chat.z.ai:443:443/"))
        // Shapes URL parsers silently rewrite are rejected, not normalized.
        assertFalse(glm.allowsUrl("https://chat.z.ai\\@evil.example/"))
        assertFalse(glm.allowsUrl("https://chat.z.ai /"))
        assertFalse(glm.allowsUrl("https://chat.z.ai./"))
        assertFalse(glm.allowsUrl("https://chat_z.ai/"))
        assertNull(WebPreset.hostOf("https://chat.z.ai@evil.example/"))
        assertNull(WebPreset.hostOf("http://chat.z.ai/"))
        assertEquals("chat.z.ai", WebPreset.hostOf("https://chat.z.ai:443/c/1"))
    }

    @Test
    fun `baseline lives in kotlin and is passed to the poll script`() {
        // No dispatched send: explicit error, never a fallback baseline.
        val unarmed = RoomWebBridge.pollScript(WebPresets.GLM, MEMBER)
        assertTrue(unarmed.contains("the send baseline is missing"))
        assertTrue(unarmed.contains("refusing to import an existing reply"))
        assertFalse(unarmed.contains("var baseline ="))
        assertTrue(poll(PollArgs()) is WebBridgeOutcome.Failed)

        assertEquals(WebBridgeOutcome.Sent, dispatch(evidence = "user-message"))
        val armed = RoomWebBridge.pollScript(WebPresets.GLM, MEMBER)
        // The Kotlin-held baseline, pre-send URL, and unique turn marker
        // are passed in; nothing is read back from window, and no packet
        // text rides along for matching any more.
        assertTrue(armed.contains("var baseline = 2;"))
        assertTrue(armed.contains(RoomWebBridge.jsString("https://chat.z.ai/")))
        assertTrue(armed.contains(RoomWebBridge.jsString(markers.getValue(MEMBER))))
        assertFalse(armed.contains("room packet line one"))
        assertFalse(armed.replace("delete window.__sodBaseline", "").contains("__sodBaseline"))
        // Candidate extraction: beyond the baseline, or anchored after
        // our rendered user message once navigation invalidates counts.
        assertTrue(armed.contains("assistants.slice(baseline)"))
        assertTrue(armed.contains("matchedUsers(marker)"))
        assertTrue(armed.contains("var matchedCountBefore = 0;"))
        assertTrue(armed.contains("matchedCount > matchedCountBefore"))
        assertTrue(armed.contains("anchoredAssistantText(matched)"))

        // A probe outcome clears the armed turn: no stale import path.
        outcome("""{"status":"ready","preset":"glm","member":"member-1"}""")
        assertTrue(RoomWebBridge.pollScript(WebPresets.GLM, MEMBER).contains("the send baseline is missing"))
        assertTrue(poll(PollArgs()) is WebBridgeOutcome.Failed)
    }

    @Test
    fun `send clicks once and dispatches without demanding same-tick evidence`() {
        val send = RoomWebBridge.sendScript(WebPresets.GLM, MEMBER, "room packet")
        // Exactly one click path, evidence sampled after it, then the
        // dispatched answer carries the baselines to Kotlin.
        assertEquals(1, send.split("btn.click()").size - 1)
        val clickAt = send.indexOf("btn.click()")
        val evidenceAt = send.indexOf("var evidence = sendEvidence(baseline, marker, matchedCountBefore)")
        val dispatchedAt = send.indexOf("out('dispatched'")
        assertTrue(clickAt in 0 until evidenceAt)
        assertTrue(evidenceAt in 0 until dispatchedAt)
        assertTrue(send.contains("baseline: baseline"))
        assertTrue(send.contains("matchedCountBefore: matchedCountBefore"))
        // The unique marker is checked absent before typing, and the
        // text actually typed is the packet plus the marker at its end
        // (visible in the service conversation as our last line).
        assertTrue(
            send.indexOf("matchedCountBefore = matchedUsers(marker).length") <
                send.indexOf("typeInto(c, typedPacket)"),
        )
        assertTrue(send.contains("if (matchedCountBefore > 0)"))
        assertTrue(
            send.indexOf("the unique turn marker was already present") <
                send.indexOf("typeInto(c, typedPacket)"),
        )
        assertTrue(send.contains(RoomWebBridge.jsString(markerOf(send))))
        assertTrue(send.contains("var typedPacket = packet + '\\n\\n' + marker;"))
        // Every send mints a fresh marker: two turns never share one.
        val secondSend = RoomWebBridge.sendScript(WebPresets.GLM, MEMBER, "room packet")
        assertFalse(markerOf(send) == markerOf(secondSend))
        assertTrue(send.contains("hrefBefore: hrefBefore"))
        // No evidence in the click tick is not a failed send any more,
        // and a bare URL change is not evidence.
        assertFalse(send.contains("sending was not confirmed by the page"))
        assertFalse(send.contains("'navigated'"))
        listOf("user-message", "assistant-started", "generating")
            .forEach { evidence -> assertTrue(send.contains("'$evidence'")) }
        // A cleared composer is not send evidence any more.
        assertFalse(send.contains("'composer-cleared'"))
        // The old bare "sent" protocol is rejected, evidence or not: a
        // send without baselines cannot be tracked or imported from.
        assertTrue(outcome("""{"status":"sent","preset":"glm","member":"member-1"}""") is WebBridgeOutcome.Failed)
        assertTrue(
            outcome("""{"status":"sent","preset":"glm","member":"member-1","confirmed":"composer-cleared"}""")
                is WebBridgeOutcome.Failed,
        )
    }

    @Test
    fun `dispatched requires a pending send and valid baselines`() {
        // No sendScript preceded this: nothing to arm.
        assertTrue(
            outcome(
                """{"status":"dispatched","preset":"glm","member":"member-1","evidence":"","baseline":0,""" +
                    """"userBaseline":0,"hrefBefore":"https://chat.z.ai/","href":"https://chat.z.ai/"}""",
            ) is WebBridgeOutcome.Failed,
        )
        // Unknown evidence (including the old "navigated" and the
        // dropped "composer-cleared") refuses.
        assertTrue(dispatch(evidence = "navigated") is WebBridgeOutcome.Failed)
        assertTrue(dispatch(evidence = "clicked") is WebBridgeOutcome.Failed)
        assertTrue(dispatch(evidence = "composer-cleared") is WebBridgeOutcome.Failed)
        // Negative or missing baselines refuse.
        assertTrue(dispatch(baseline = -1) is WebBridgeOutcome.Failed)
        RoomWebBridge.sendScript(WebPresets.GLM, MEMBER, "room packet")
        assertTrue(
            outcome(
                """{"status":"dispatched","preset":"glm","member":"member-1","evidence":"",""" +
                    """"hrefBefore":"https://chat.z.ai/","href":"https://chat.z.ai/"}""",
            ) is WebBridgeOutcome.Failed,
        )
        // The unique marker already on the page before sending refuses
        // explicitly, even at a count the old snippet logic accepted:
        // no later match could prove this turn rendered.
        val preExisting = dispatch(matchedCountBefore = 1)
        assertTrue(preExisting is WebBridgeOutcome.Failed)
        assertTrue(
            (preExisting as WebBridgeOutcome.Failed).reason
                .contains("unique turn marker was already present"),
        )
        assertTrue(dispatch(matchedCountBefore = 2) is WebBridgeOutcome.Failed)
        // A refused dispatch leaves no armed turn behind.
        assertTrue(poll(PollArgs()) is WebBridgeOutcome.Failed)
    }

    @Test
    fun `confirmation is asynchronous across polls, not same-tick`() {
        // Click tick showed nothing: dispatched, not failed, not retried.
        assertEquals(WebBridgeOutcome.Sent, dispatch(evidence = ""))
        // Polls with no evidence pend; no reply is imported meanwhile,
        // even if a candidate string somehow rides along.
        assertEquals(WebBridgeOutcome.Pending(""), poll(PollArgs(text = "stale candidate")))
        assertEquals(WebBridgeOutcome.Pending(""), poll(PollArgs()))
        // Evidence arriving on a later poll confirms (here the new
        // blocks beyond the baselines; the cleared composer alongside
        // them is not what confirms), and the reply is importable.
        assertEquals(
            WebBridgeOutcome.Reply("the reply"),
            poll(PollArgs(composerCleared = true, userCount = 2, assistantCount = 3, text = "the reply")),
        )
    }

    @Test
    fun `a cleared composer alone never confirms a send`() {
        assertEquals(WebBridgeOutcome.Sent, dispatch(evidence = ""))
        // Composer empty, counts still at baseline, no marker match: the
        // owner or the page may have cleared it without submitting, so
        // this pends and imports nothing, however often it repeats.
        repeat(3) {
            assertEquals(
                WebBridgeOutcome.Pending(""),
                poll(PollArgs(composerCleared = true, text = "candidate reply")),
            )
        }
        // Real evidence still confirms afterwards.
        assertEquals(
            WebBridgeOutcome.Reply("the reply"),
            poll(PollArgs(userCount = 2, assistantCount = 3, text = "the reply")),
        )
        // Tracker level: composer-cleared alone neither confirms nor
        // survives the confirmation deadline.
        val tracker = tracker(dispatchedAt = 0L)
        val clearedOnly = observation(composerCleared = true, candidateText = "candidate")
        assertEquals(WebTurnDecision.Pending(""), tracker.observe(clearedOnly, 1_000L))
        assertFalse(tracker.confirmed)
        val failed =
            tracker.observe(clearedOnly, WebTurnTracker.CONFIRM_TIMEOUT_MILLIS + 1)
        assertTrue(failed is WebTurnDecision.Failed)
    }

    @Test
    fun `navigating to an older longer conversation never imports its reply`() {
        // Confirmed send in a short conversation (baseline 1/1). Under
        // the old static-snippet logic the older conversation below —
        // three user blocks repeating the same first line — would have
        // out-counted matchedCountBefore=1 and anchored its reply. With
        // the unique marker it matches zero times.
        assertEquals(
            WebBridgeOutcome.Sent,
            dispatch(evidence = "user-message", baseline = 1, userBaseline = 1),
        )
        val oldConversation =
            PollArgs(
                href = "https://chat.z.ai/c/old-longer",
                composerCleared = true,
                userCount = 4,
                assistantCount = 4,
                matchedCount = 0,
                candidateAnchored = true,
                text = "old conversation reply",
            )
        assertEquals(WebBridgeOutcome.Pending(""), poll(oldConversation))
        assertEquals(WebBridgeOutcome.Pending(""), poll(oldConversation))

        // Tracker level, with the clock: pending through the navigation
        // grace, then a loud failure — the old reply is never imported.
        val tracker = tracker(dispatchedAt = 0L, initiallyConfirmed = true)
        val elsewhere =
            observation(
                href = "https://chat.z.ai/c/old-longer",
                composerCleared = true,
                userCount = 4,
                assistantCount = 4,
                matchedCount = 0,
                candidateAnchored = true,
                candidateText = "old conversation reply",
            )
        assertEquals(WebTurnDecision.Pending(""), tracker.observe(elsewhere, 5_000L))
        assertEquals(
            WebTurnDecision.Pending(""),
            tracker.observe(elsewhere, 5_000L + WebTurnTracker.NAVIGATION_GRACE_MILLIS),
        )
        val failed =
            tracker.observe(elsewhere, 5_000L + WebTurnTracker.NAVIGATION_GRACE_MILLIS + 1)
        assertTrue(failed is WebTurnDecision.Failed)
        assertTrue((failed as WebTurnDecision.Failed).reason.contains("refusing to import"))
    }
}

/**
 * Turn-confirmation half of the web-bridge tests: navigation, the
 * unique-marker anchor, tracker deadlines, and per-member isolation.
 * Split from [RoomWebBridgeSecurityTest] only to keep each class
 * readable; the fixture and the contract under test are the same.
 */
class RoomWebBridgeTurnTest : WebBridgeFixture() {
    @Test
    fun `navigation must re-prove our message before any import`() {
        // First turn from the home page: no blocks yet, navigation to the
        // new conversation resets the counts to this turn's blocks only.
        assertEquals(
            WebBridgeOutcome.Sent,
            dispatch(evidence = "", baseline = 0, userBaseline = 0),
        )
        // Navigated to a conversation whose reply is not proven ours:
        // pend, never import the candidate, however settled it looks.
        assertEquals(
            WebBridgeOutcome.Pending(""),
            poll(PollArgs(href = "https://chat.z.ai/c/123", assistantCount = 1, text = "old reply")),
        )
        assertEquals(
            WebBridgeOutcome.Pending(""),
            poll(
                PollArgs(
                    href = "https://chat.z.ai/c/123",
                    assistantCount = 1,
                    generating = true,
                    text = "streaming old reply",
                ),
            ),
        )
        // Our rendered user message on the new page confirms and anchors.
        assertEquals(
            WebBridgeOutcome.Reply("new reply"),
            poll(
                PollArgs(
                    href = "https://chat.z.ai/c/123",
                    userCount = 1,
                    assistantCount = 1,
                    matchedCount = 1,
                    candidateAnchored = true,
                    text = "new reply",
                ),
            ),
        )
    }

    @Test
    fun `same-tick evidence is void once the page has navigated`() {
        // User-message evidence AND URL already changed in the click
        // tick: the counts were measured on the old page, so this is
        // unconfirmed until our marker renders on the new page.
        assertEquals(
            WebBridgeOutcome.Sent,
            dispatch(
                evidence = "user-message",
                baseline = 0,
                userBaseline = 0,
                href = "https://chat.z.ai/c/9",
            ),
        )
        assertEquals(
            WebBridgeOutcome.Pending(""),
            poll(PollArgs(href = "https://chat.z.ai/c/9", composerCleared = true, text = "old reply")),
        )
        assertEquals(
            WebBridgeOutcome.Reply("anchored reply"),
            poll(
                PollArgs(
                    href = "https://chat.z.ai/c/9",
                    userCount = 1,
                    assistantCount = 1,
                    matchedCount = 1,
                    candidateAnchored = true,
                    text = "anchored reply",
                ),
            ),
        )
    }

    @Test
    fun `tracker fails an unconfirmed dispatch at its deadline`() {
        val tracker = tracker(dispatchedAt = 1_000L)
        val noEvidence = observation()
        assertTrue(tracker.observe(noEvidence, 2_000L) is WebTurnDecision.Pending)
        assertFalse(tracker.confirmed)
        val failed = tracker.observe(noEvidence, 1_000L + WebTurnTracker.CONFIRM_TIMEOUT_MILLIS + 1)
        assertTrue(failed is WebTurnDecision.Failed)
        assertTrue((failed as WebTurnDecision.Failed).reason.contains("not sent twice"))
    }

    @Test
    fun `tracker never imports from a navigated page without our message`() {
        val tracker = tracker(dispatchedAt = 0L, initiallyConfirmed = true)
        val elsewhere = observation(href = "https://chat.z.ai/c/other", candidateText = "old reply")
        assertEquals(WebTurnDecision.Pending(""), tracker.observe(elsewhere, 5_000L))
        val failed = tracker.observe(elsewhere, 5_000L + WebTurnTracker.NAVIGATION_GRACE_MILLIS + 1)
        assertTrue(failed is WebTurnDecision.Failed)
        assertTrue((failed as WebTurnDecision.Failed).reason.contains("refusing to import"))
    }

    @Test
    fun `tracker confirms on late evidence and pends while generating`() {
        val tracker = tracker(dispatchedAt = 0L)
        val generating =
            observation(generating = true, assistantCount = 3, candidateText = "partial")
        assertEquals(WebTurnDecision.Pending("partial"), tracker.observe(generating, 3_000L))
        assertTrue(tracker.confirmed)
        val settled = observation(assistantCount = 3, candidateText = "final")
        assertEquals(WebTurnDecision.Reply("final"), tracker.observe(settled, 5_000L))
    }

    @Test
    fun `tracker refuses a conversation that shrank below the baseline`() {
        val tracker = tracker(dispatchedAt = 0L, initiallyConfirmed = true)
        val shrank = observation(assistantCount = 1, candidateText = "someone else's reply")
        val failed = tracker.observe(shrank, 2_000L)
        assertTrue(failed is WebTurnDecision.Failed)
        assertTrue((failed as WebTurnDecision.Failed).reason.contains("another conversation"))
        // But our anchored message overrides the count check: virtualized
        // lists shrink legitimately, and the anchor is the real proof.
        val anchored =
            observation(
                assistantCount = 1,
                userCount = 2,
                matchedCount = 1,
                candidateAnchored = true,
                candidateText = "anchored",
            )
        val anchoredTracker = tracker(dispatchedAt = 0L, initiallyConfirmed = true)
        assertEquals(WebTurnDecision.Reply("anchored"), anchoredTracker.observe(anchored, 4_000L))
    }

    @Test
    fun `turn marker wraps the unique turn id`() {
        assertEquals("[sod-turn:abc-123]", WebTurnTracker.turnMarker("abc-123"))
    }

    @Test
    fun `send refuses while a previous reply is still generating`() {
        val send = RoomWebBridge.sendScript(WebPresets.GLM, MEMBER, "room packet")
        assertTrue(send.contains("still generating the previous reply; nothing was sent"))
        // The guard runs before typing, so the packet never lands in a
        // composer whose send would queue behind the previous turn.
        assertTrue(send.indexOf("still generating") < send.indexOf("typeInto(c, typedPacket)"))
    }

    @Test
    fun `second turn with same first line does not import the previous reply`() {
        // Turn two repeats turn one's packet, but its marker is fresh:
        // the previous turn's block carries the old marker, so this
        // turn's marker count before sending is zero.
        val firstMarker =
            markerOf(
                RoomWebBridge.sendScript(
                    WebPresets.GLM,
                    MEMBER,
                    "repeat packet line\nsecond turn body",
                ),
            )
        assertEquals(
            WebBridgeOutcome.Sent,
            dispatch(
                evidence = "",
                baseline = 1,
                userBaseline = 1,
                matchedCountBefore = 0,
                packet = "repeat packet line\nsecond turn body",
            ),
        )
        assertFalse(firstMarker == markers.getValue(MEMBER))
        // Slow render: only the previous turn's block and reply are
        // visible, matching this turn's marker zero times. That must
        // neither confirm nor import, cleared composer or not.
        assertEquals(
            WebBridgeOutcome.Pending(""),
            poll(
                PollArgs(
                    userCount = 1,
                    assistantCount = 1,
                    matchedCount = 0,
                    candidateAnchored = true,
                    text = "previous reply",
                ),
            ),
        )
        assertEquals(
            WebBridgeOutcome.Pending(""),
            poll(
                PollArgs(
                    composerCleared = true,
                    userCount = 1,
                    assistantCount = 1,
                    matchedCount = 0,
                    candidateAnchored = true,
                    text = "previous reply",
                ),
            ),
        )
        // This turn's marker rendering is its message: its reply imports.
        assertEquals(
            WebBridgeOutcome.Reply("new reply"),
            poll(
                PollArgs(
                    userCount = 2,
                    assistantCount = 2,
                    matchedCount = 1,
                    candidateAnchored = true,
                    text = "new reply",
                ),
            ),
        )
    }

    @Test
    fun `navigated page without this turn marker does not import`() {
        assertEquals(
            WebBridgeOutcome.Sent,
            dispatch(
                evidence = "",
                baseline = 1,
                userBaseline = 1,
                matchedCountBefore = 0,
                hrefBefore = "https://chat.z.ai/c/1",
                packet = "repeat packet line\nsecond turn body",
            ),
        )
        // URL moved but the DOM shows no block with this turn's marker,
        // only an earlier reply: pending, never that reply.
        assertEquals(
            WebBridgeOutcome.Pending(""),
            poll(
                PollArgs(
                    href = "https://chat.z.ai/c/2",
                    userCount = 1,
                    assistantCount = 1,
                    matchedCount = 0,
                    candidateAnchored = true,
                    text = "previous reply",
                ),
            ),
        )
        assertEquals(
            WebBridgeOutcome.Reply("new reply"),
            poll(
                PollArgs(
                    href = "https://chat.z.ai/c/2",
                    userCount = 2,
                    assistantCount = 2,
                    matchedCount = 1,
                    candidateAnchored = true,
                    text = "new reply",
                ),
            ),
        )
    }

    @Test
    fun `two members on the same preset keep independent turns`() {
        // Same preset, different members/accounts, different packets and
        // baselines: neither send may clobber the other's tracker.
        assertEquals(
            WebBridgeOutcome.Sent,
            dispatch(
                memberId = MEMBER,
                baseline = 0,
                userBaseline = 0,
                packet = "alpha packet line\nalpha body",
            ),
        )
        assertEquals(
            WebBridgeOutcome.Sent,
            dispatch(
                memberId = SECOND_MEMBER,
                baseline = 5,
                userBaseline = 3,
                packet = "beta packet line\nbeta body",
            ),
        )
        val alphaPoll = RoomWebBridge.pollScript(WebPresets.GLM, MEMBER)
        val betaPoll = RoomWebBridge.pollScript(WebPresets.GLM, SECOND_MEMBER)
        assertTrue(alphaPoll.contains("var baseline = 0;"))
        assertTrue(alphaPoll.contains(RoomWebBridge.jsString(markers.getValue(MEMBER))))
        assertFalse(alphaPoll.contains("alpha packet line"))
        assertTrue(betaPoll.contains("var baseline = 5;"))
        assertTrue(betaPoll.contains(RoomWebBridge.jsString(markers.getValue(SECOND_MEMBER))))
        assertFalse(betaPoll.contains("beta packet line"))
        assertFalse(markers.getValue(MEMBER) == markers.getValue(SECOND_MEMBER))

        assertEquals(
            WebBridgeOutcome.Reply("alpha reply"),
            poll(
                PollArgs(
                    memberId = MEMBER,
                    userCount = 1,
                    assistantCount = 1,
                    matchedCount = 1,
                    candidateAnchored = true,
                    text = "alpha reply",
                ),
            ),
        )
        // A probe outcome for the first member clears only its own turn.
        outcome(
            "{\"status\":\"ready\",\"preset\":\"glm\",\"member\":\"$MEMBER\"}",
            MEMBER,
        )
        assertTrue(
            RoomWebBridge.pollScript(WebPresets.GLM, MEMBER)
                .contains("the send baseline is missing"),
        )
        // The second member's result parsed as the first member is
        // refused and leaves the second member's tracker intact.
        assertTrue(
            outcome(
                "{\"status\":\"poll\",\"preset\":\"glm\",\"member\":\"$SECOND_MEMBER\"," +
                    "\"href\":\"https://chat.z.ai/\",\"composerCleared\":true," +
                    "\"userCount\":4,\"assistantCount\":6,\"matchedCount\":1," +
                    "\"candidateAnchored\":true,\"generating\":false," +
                    "\"text\":\"beta reply\"}",
                MEMBER,
            ) is WebBridgeOutcome.Failed,
        )
        assertEquals(
            WebBridgeOutcome.Reply("beta reply"),
            poll(
                PollArgs(
                    memberId = SECOND_MEMBER,
                    userCount = 4,
                    assistantCount = 6,
                    matchedCount = 1,
                    candidateAnchored = true,
                    text = "beta reply",
                ),
            ),
        )
    }
}
