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
 * of being retried into a double send.
 *
 * Script assertions are on the generated script text (there is no JS
 * engine in unit tests); the parser, allowlist, and tracker assertions
 * execute the real Kotlin code.
 */
class RoomWebBridgeSecurityTest {
    @Before
    fun clearTurns() {
        // A probe outcome clears any turn a previous test armed.
        WebPresets.ALL.forEach { preset ->
            outcome("""{"status":"ready","preset":"${preset.id}"}""")
        }
    }

    private fun allScripts(preset: WebPreset): List<String> =
        listOf(
            RoomWebBridge.probeScript(preset),
            RoomWebBridge.sendScript(preset, "room packet"),
            RoomWebBridge.pollScript(preset),
        )

    /** Wraps [json] the way evaluateJavascript hands a string result back. */
    private fun outcome(json: String): WebBridgeOutcome =
        RoomWebBridge.parseOutcome("\"" + json.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")

    /** Runs phase one for [preset] and feeds the dispatched answer back. */
    private fun dispatch(
        preset: WebPreset = WebPresets.GLM,
        evidence: String = "",
        baseline: Int = 2,
        userBaseline: Int = 1,
        hrefBefore: String = "https://chat.z.ai/",
        href: String = hrefBefore,
        packet: String = "room packet line one\nmore packet text",
    ): WebBridgeOutcome {
        RoomWebBridge.sendScript(preset, packet)
        return outcome(
            """{"status":"dispatched","preset":"${preset.id}","via":"button",""" +
                """"evidence":"$evidence","baseline":$baseline,"userBaseline":$userBaseline,""" +
                """"hrefBefore":"$hrefBefore","href":"$href"}""",
        )
    }

    /** Feeds one poll observation for [preset] through the tracker. */
    private fun poll(
        preset: WebPreset = WebPresets.GLM,
        href: String = "https://chat.z.ai/",
        composerCleared: Boolean = false,
        userCount: Int = 1,
        assistantCount: Int = 2,
        userMatched: Boolean = false,
        generating: Boolean = false,
        text: String = "",
    ): WebBridgeOutcome =
        outcome(
            """{"status":"poll","preset":"${preset.id}","href":"$href",""" +
                """"composerCleared":$composerCleared,"userCount":$userCount,""" +
                """"assistantCount":$assistantCount,"userMatched":$userMatched,""" +
                """"generating":$generating,"text":"$text"}""",
        )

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
        val unarmed = RoomWebBridge.pollScript(WebPresets.GLM)
        assertTrue(unarmed.contains("the send baseline is missing"))
        assertTrue(unarmed.contains("refusing to import an existing reply"))
        assertFalse(unarmed.contains("var baseline ="))
        assertTrue(poll() is WebBridgeOutcome.Failed)

        assertEquals(WebBridgeOutcome.Sent, dispatch(evidence = "composer-cleared"))
        val armed = RoomWebBridge.pollScript(WebPresets.GLM)
        // The Kotlin-held baseline, pre-send URL, and packet snippet are
        // passed in; nothing is read back from window.
        assertTrue(armed.contains("var baseline = 2;"))
        assertTrue(armed.contains(RoomWebBridge.jsString("https://chat.z.ai/")))
        assertTrue(armed.contains(RoomWebBridge.jsString("room packet line one")))
        assertFalse(armed.replace("delete window.__sodBaseline", "").contains("__sodBaseline"))
        // Candidate extraction: beyond the baseline, or anchored after
        // our rendered user message once navigation invalidates counts.
        assertTrue(armed.contains("assistants.slice(baseline)"))
        assertTrue(armed.contains("matchedUser(snippet)"))
        assertTrue(armed.contains("anchoredAssistantText(matched)"))

        // A probe outcome clears the armed turn: no stale import path.
        outcome("""{"status":"ready","preset":"glm"}""")
        assertTrue(RoomWebBridge.pollScript(WebPresets.GLM).contains("the send baseline is missing"))
        assertTrue(poll() is WebBridgeOutcome.Failed)
    }

    @Test
    fun `send clicks once and dispatches without demanding same-tick evidence`() {
        val send = RoomWebBridge.sendScript(WebPresets.GLM, "room packet")
        // Exactly one click path, evidence sampled after it, then the
        // dispatched answer carries the baselines to Kotlin.
        assertEquals(1, send.split("btn.click()").size - 1)
        val clickAt = send.indexOf("btn.click()")
        val evidenceAt = send.indexOf("sendEvidence(c, baseline, userBaseline)")
        val dispatchedAt = send.indexOf("out('dispatched'")
        assertTrue(clickAt in 0 until evidenceAt)
        assertTrue(evidenceAt in 0 until dispatchedAt)
        assertTrue(send.contains("baseline: baseline"))
        assertTrue(send.contains("hrefBefore: hrefBefore"))
        // No evidence in the click tick is not a failed send any more,
        // and a bare URL change is not evidence.
        assertFalse(send.contains("sending was not confirmed by the page"))
        assertFalse(send.contains("'navigated'"))
        listOf("composer-cleared", "user-message", "assistant-started", "generating")
            .forEach { evidence -> assertTrue(send.contains("'$evidence'")) }
        // The old bare "sent" protocol is rejected, evidence or not: a
        // send without baselines cannot be tracked or imported from.
        assertTrue(outcome("""{"status":"sent","preset":"glm"}""") is WebBridgeOutcome.Failed)
        assertTrue(
            outcome("""{"status":"sent","preset":"glm","confirmed":"composer-cleared"}""")
                is WebBridgeOutcome.Failed,
        )
    }

    @Test
    fun `dispatched requires a pending send and valid baselines`() {
        // No sendScript preceded this: nothing to arm.
        assertTrue(
            outcome(
                """{"status":"dispatched","preset":"glm","evidence":"","baseline":0,""" +
                    """"userBaseline":0,"hrefBefore":"https://chat.z.ai/","href":"https://chat.z.ai/"}""",
            ) is WebBridgeOutcome.Failed,
        )
        // Unknown evidence (including the old "navigated") refuses.
        assertTrue(dispatch(evidence = "navigated") is WebBridgeOutcome.Failed)
        assertTrue(dispatch(evidence = "clicked") is WebBridgeOutcome.Failed)
        // Negative or missing baselines refuse.
        assertTrue(dispatch(baseline = -1) is WebBridgeOutcome.Failed)
        RoomWebBridge.sendScript(WebPresets.GLM, "room packet")
        assertTrue(
            outcome(
                """{"status":"dispatched","preset":"glm","evidence":"",""" +
                    """"hrefBefore":"https://chat.z.ai/","href":"https://chat.z.ai/"}""",
            ) is WebBridgeOutcome.Failed,
        )
        // A refused dispatch leaves no armed turn behind.
        assertTrue(poll() is WebBridgeOutcome.Failed)
    }

    @Test
    fun `confirmation is asynchronous across polls, not same-tick`() {
        // Click tick showed nothing: dispatched, not failed, not retried.
        assertEquals(WebBridgeOutcome.Sent, dispatch(evidence = ""))
        // Polls with no evidence pend; no reply is imported meanwhile,
        // even if a candidate string somehow rides along.
        assertEquals(WebBridgeOutcome.Pending(""), poll(text = "stale candidate"))
        assertEquals(WebBridgeOutcome.Pending(""), poll())
        // Evidence arriving on a later poll confirms, and the new reply
        // beyond the baseline is then importable.
        assertEquals(
            WebBridgeOutcome.Reply("the reply"),
            poll(composerCleared = true, userCount = 2, assistantCount = 3, text = "the reply"),
        )
    }

    @Test
    fun `navigation must re-prove our message before any import`() {
        assertEquals(WebBridgeOutcome.Sent, dispatch(evidence = ""))
        // Navigated to a conversation whose reply is not proven ours:
        // pend, never import the candidate, however settled it looks.
        assertEquals(
            WebBridgeOutcome.Pending(""),
            poll(href = "https://chat.z.ai/c/123", assistantCount = 1, text = "old reply"),
        )
        assertEquals(
            WebBridgeOutcome.Pending(""),
            poll(
                href = "https://chat.z.ai/c/123",
                assistantCount = 1,
                generating = true,
                text = "streaming old reply",
            ),
        )
        // Our rendered user message on the new page confirms and anchors.
        assertEquals(
            WebBridgeOutcome.Reply("new reply"),
            poll(
                href = "https://chat.z.ai/c/123",
                userCount = 1,
                assistantCount = 1,
                userMatched = true,
                text = "new reply",
            ),
        )
    }

    @Test
    fun `same-tick evidence is void once the page has navigated`() {
        // Composer cleared AND URL already changed in the click tick: the
        // counts were measured on the old page, so this is unconfirmed
        // until our user message renders on the new page.
        assertEquals(
            WebBridgeOutcome.Sent,
            dispatch(evidence = "composer-cleared", href = "https://chat.z.ai/c/9"),
        )
        assertEquals(
            WebBridgeOutcome.Pending(""),
            poll(href = "https://chat.z.ai/c/9", composerCleared = true, text = "old reply"),
        )
        assertEquals(
            WebBridgeOutcome.Reply("anchored reply"),
            poll(href = "https://chat.z.ai/c/9", userMatched = true, text = "anchored reply"),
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
            observation(assistantCount = 1, userMatched = true, candidateText = "anchored")
        val anchoredTracker = tracker(dispatchedAt = 0L, initiallyConfirmed = true)
        assertEquals(WebTurnDecision.Reply("anchored"), anchoredTracker.observe(anchored, 4_000L))
    }

    @Test
    fun `packet snippet is the first line, collapsed and capped`() {
        assertEquals(
            "hello room",
            WebTurnTracker.snippetOf("\n  hello   room  \nsecond line"),
        )
        assertEquals("", WebTurnTracker.snippetOf("  \n "))
        assertEquals(80, WebTurnTracker.snippetOf("x".repeat(200)).length)
    }

    @Test
    fun `send refuses while a previous reply is still generating`() {
        val send = RoomWebBridge.sendScript(WebPresets.GLM, "room packet")
        assertTrue(send.contains("still generating the previous reply; nothing was sent"))
        // The guard runs before typing, so the packet never lands in a
        // composer whose send would queue behind the previous turn.
        assertTrue(send.indexOf("still generating") < send.indexOf("typeInto(c, packet)"))
    }

    private fun tracker(
        dispatchedAt: Long,
        initiallyConfirmed: Boolean = false,
        initiallyNavigated: Boolean = false,
    ): WebTurnTracker =
        WebTurnTracker(
            assistantBaseline = 2,
            userBaseline = 1,
            hrefBefore = "https://chat.z.ai/",
            packetSnippet = "room packet line one",
            dispatchedAtMillis = dispatchedAt,
            initiallyConfirmed = initiallyConfirmed,
            initiallyNavigated = initiallyNavigated,
        )

    private fun observation(
        href: String = "https://chat.z.ai/",
        composerCleared: Boolean = false,
        userCount: Int = 1,
        assistantCount: Int = 2,
        userMatched: Boolean = false,
        generating: Boolean = false,
        candidateText: String = "",
    ): WebPollObservation =
        WebPollObservation(
            href = href,
            composerCleared = composerCleared,
            userCount = userCount,
            assistantCount = assistantCount,
            userMatched = userMatched,
            generating = generating,
            candidateText = candidateText,
        )
}
