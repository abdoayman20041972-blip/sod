package com.yugahashimoto.andcode.feature.room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Web-member blockers from the PR28 review, section A:
 * (1) no fetch hook / network capture and no packet or stream text left
 * on `window` — the bridge is DOM-only as its contract states;
 * (2) every injected script re-checks https + the exact chat host inside
 * the page, presets are narrowed to the chat host, and the URL parser
 * rejects userinfo, non-443 ports, and plain http;
 * (3) a missing send baseline fails explicitly instead of importing an
 * existing reply, and "sent" requires page evidence of submission.
 *
 * Script assertions are on the generated script text (there is no JS
 * engine in unit tests); the parser and allowlist assertions execute
 * the real Kotlin code.
 */
class RoomWebBridgeSecurityTest {
    private fun allScripts(preset: WebPreset): List<String> =
        listOf(
            RoomWebBridge.probeScript(preset),
            RoomWebBridge.sendScript(preset, "room packet"),
            RoomWebBridge.pollScript(preset),
        )

    /** Wraps [json] the way evaluateJavascript hands a string result back. */
    private fun outcome(json: String): WebBridgeOutcome =
        RoomWebBridge.parseOutcome("\"" + json.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")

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
                // Legacy state from an older bridge is actively cleared.
                assertTrue(script.contains("delete window.__sodPacket"))
                assertTrue(script.contains("delete window.__sodStreamText"))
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
    fun `missing baseline fails explicitly instead of importing an old reply`() {
        val poll = RoomWebBridge.pollScript(WebPresets.GLM)
        // No baseline (reload after sending) is an error, never base 0.
        assertTrue(poll.contains("typeof base !== 'number'"))
        assertTrue(poll.contains("refusing to import an existing reply"))
        assertFalse(poll.contains("__sodBaseline === 'number') ?"))
        assertFalse(poll.contains(": 0;"))
        // A conversation that shrank below the baseline is refused too.
        assertTrue(poll.contains("blocks.length < base"))
        assertTrue(poll.contains("refusing to import a reply from another conversation"))
        // The reply comes from the DOM block beyond the baseline only.
        assertTrue(poll.contains("blocks.slice(base)"))
        assertFalse(poll.contains("extractStreamText"))
        // Polling keeps the baseline for the caller's stability check;
        // the probe and send scripts clear stale baselines instead.
        assertFalse(poll.contains("delete window.__sodBaseline"))
        assertTrue(RoomWebBridge.probeScript(WebPresets.GLM).contains("delete window.__sodBaseline"))
        assertTrue(
            RoomWebBridge.sendScript(WebPresets.GLM, "packet").contains("delete window.__sodBaseline"),
        )
    }

    @Test
    fun `sent requires page evidence, checked after the click`() {
        val send = RoomWebBridge.sendScript(WebPresets.GLM, "room packet")
        // Evidence is gathered after triggering send, before answering.
        val clickAt = send.indexOf("btn.click()")
        val evidenceAt = send.indexOf("sendEvidence(c, baseline, userBaseline, hrefBefore)")
        val sentAt = send.indexOf("out('sent'")
        assertTrue(clickAt in 0 until evidenceAt)
        assertTrue(evidenceAt in 0 until sentAt)
        // No evidence: explicit error, baseline cleared, no import path.
        assertTrue(send.contains("sending was not confirmed by the page"))
        listOf("composer-cleared", "user-message", "assistant-started", "generating", "navigated")
            .forEach { evidence ->
                assertTrue(send.contains("'$evidence'"))
                assertEquals(
                    WebBridgeOutcome.Sent,
                    outcome("""{"status":"sent","confirmed":"$evidence"}"""),
                )
            }
        // A bare click reported as sent is rejected by the parser.
        assertTrue(outcome("""{"status":"sent"}""") is WebBridgeOutcome.Failed)
        assertTrue(outcome("""{"status":"sent","via":"button"}""") is WebBridgeOutcome.Failed)
        assertTrue(
            outcome("""{"status":"sent","confirmed":"clicked"}""") is WebBridgeOutcome.Failed,
        )
    }

    @Test
    fun `send refuses while a previous reply is still generating`() {
        val send = RoomWebBridge.sendScript(WebPresets.GLM, "room packet")
        assertTrue(send.contains("still generating the previous reply; nothing was sent"))
        // The guard runs before typing, so the packet never lands in a
        // composer whose send would queue behind the previous turn.
        assertTrue(send.indexOf("still generating") < send.indexOf("typeInto(c, packet)"))
    }
}
