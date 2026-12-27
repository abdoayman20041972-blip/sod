package com.yugahashimoto.andcode.feature.room

import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 11: web member definitions/classification, bridge script building
 * and strict result parsing, reply stability, loud failure, the web broker,
 * and the GLM official-free-key protocol shaping. No live account, page, or
 * key is involved; selectors stay unverified until a real-device trial.
 */
class RoomPhase11Test {
    /**
     * Wraps [innerJson] the way evaluateJavascript hands a string result
     * back: a JSON string whose content is the script's JSON object.
     * Built programmatically so no test hand-escapes a double-encoded
     * literal (the hand-escaped form broke compilation once already).
     */
    private fun evaluateJavascriptResult(innerJson: String): String = "\"" + innerJson.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    @Test
    fun `web presets are exactly the five ordinary destinations`() {
        assertEquals(listOf("glm", "qwen", "deepseek", "kimi", "claude", "chatgpt"), RoomTools.WEB_PRESETS)
        assertEquals(RoomTools.WEB_PRESETS, WebPresets.ALL.map { it.id })
        WebPresets.ALL.forEach { preset ->
            assertTrue(preset.startUrl.startsWith("https://"))
            assertTrue(preset.allowsUrl(preset.startUrl))
        }
    }

    @Test
    fun `classification by tool id only`() {
        assertEquals(MemberKind.WEB, memberKindOf("web:glm"))
        assertEquals(MemberKind.WEB, memberKindOf("web:claude"))
        assertEquals(MemberKind.GLM_API, memberKindOf(RoomTools.GLM_API_TOOL))
        assertEquals(MemberKind.MANUAL, memberKindOf("manual:glm"))
        assertEquals(MemberKind.OFFICIAL, memberKindOf("opencode"))
        // An unknown web preset is not a web member and never runs as one.
        assertFalse(RoomTools.isWeb("web:unknown-service"))
        assertNull(RoomTools.webPreset("web:unknown-service"))
        assertEquals("kimi", RoomTools.webPreset("web:kimi"))
        assertTrue(isExperimentalTool("web:qwen"))
        assertTrue(isExperimentalTool(RoomTools.GLM_API_TOOL))
        assertFalse(isExperimentalTool("codex"))
    }

    @Test
    fun `preset host allowlist rejects lookalikes and other schemes`() {
        val glm = WebPresets.GLM
        assertTrue(glm.allowsUrl("https://chat.z.ai/c/123"))
        // Exact chat host only: the parent domain is not a chat page.
        assertFalse(glm.allowsUrl("https://z.ai/login"))
        assertFalse(glm.allowsUrl("https://chat.z.ai.evil.example/"))
        assertFalse(glm.allowsUrl("https://evilz.ai/"))
        assertFalse(glm.allowsUrl("https://accounts.google.com/"))
        assertFalse(glm.allowsUrl("javascript:alert(1)"))
        assertFalse(glm.allowsUrl("chat.z.ai"))
        assertTrue(WebPresets.CLAUDE.allowsUrl("https://claude.ai/new"))
        assertFalse(WebPresets.CLAUDE.allowsUrl("https://api.claude.ai.evil.example/"))
    }

    @Test
    fun `experimental setup needs no model and names its own config ref`() {
        assertEquals(ProviderModel(null, null), normalizeModelChoice("web:glm", ModelChoice.Undecided))
        assertEquals(ProviderModel(null, null), normalizeModelChoice(RoomTools.GLM_API_TOOL, ModelChoice.Undecided))
        assertEquals(ModelChoice.AccountDefault, modelChoiceOf("web:kimi", null, null))
        assertEquals(CONFIG_DIR_WEB, configDirRefFor("web:deepseek", "profile-1"))
        assertEquals(CONFIG_DIR_GLM_API, configDirRefFor(RoomTools.GLM_API_TOOL, "profile-1"))
        assertEquals(CONFIG_DIR_MANUAL, configDirRefFor("manual:glm", "profile-1"))
    }

    @Test
    fun `member setup never prints the glm key`() {
        val setup =
            MemberSetup(
                memberName = "GLM",
                mentionSlug = "glm",
                role = "helper",
                toolId = RoomTools.GLM_API_TOOL,
                modelChoice = ModelChoice.AccountDefault,
                profileChoice = ProfileChoice.New("glm free", "source"),
                glmApiKey = "synthetic-key-value",
            )
        assertFalse(setup.toString().contains("synthetic-key-value"))
        assertTrue(setup.toString().contains("present"))
    }

    @Test
    fun `send script embeds the packet as an escaped literal only`() {
        val packet = "say \"hi\"\n</script><script>alert(1)</script> \\ done"
        val script = RoomWebBridge.sendScript(WebPresets.GLM, "member-1", packet)
        assertTrue(script.contains(RoomWebBridge.jsString(packet)))
        assertFalse(script.contains("</script>"))
        assertFalse(script.contains("document.cookie"))
        assertFalse(script.contains("localStorage"))
        // The unique turn marker is appended to the typed packet (and is
        // visible in the service conversation); a fresh send mints a
        // different one.
        val marker =
            Regex("""\[sod-turn:[0-9a-fA-F-]{36}\]""").find(script)?.value
        assertTrue(marker != null)
        assertTrue(script.contains(RoomWebBridge.jsString(marker!!)))
        assertTrue(script.contains("var typedPacket = packet + '\\n\\n' + marker;"))
        val secondScript = RoomWebBridge.sendScript(WebPresets.GLM, "member-1", packet)
        assertFalse(secondScript.contains(marker))
        // Probe never carries the packet or the marker; an unarmed poll
        // carries neither either.
        assertFalse(RoomWebBridge.probeScript(WebPresets.GLM, "member-1").contains("alert(1)"))
        assertFalse(RoomWebBridge.probeScript(WebPresets.GLM, "member-1").contains(marker))
        assertFalse(RoomWebBridge.pollScript(WebPresets.GLM, "member-1").contains("alert(1)"))
    }

    @Test
    fun `bridge results parse strictly and fail loudly`() {
        // evaluateJavascript hands back a JSON encoding of the returned
        // string; the helper builds that double encoding programmatically.
        assertEquals(
            WebBridgeOutcome.Ready,
            RoomWebBridge.parseOutcome(
                "member-1",
                evaluateJavascriptResult(
                    """{"status":"ready","preset":"glm","member":"member-1"}""",
                ),
            ),
        )
        // Phase one only dispatches (one click, baselines to Kotlin);
        // confirmation and the reply arrive through poll observations.
        RoomWebBridge.sendScript(WebPresets.GLM, "member-1", "room packet")
        assertEquals(
            WebBridgeOutcome.Sent,
            RoomWebBridge.parseOutcome(
                "member-1",
                evaluateJavascriptResult(
                    """{"status":"dispatched","preset":"glm","member":"member-1",""" +
                        """"evidence":"user-message","baseline":0,"userBaseline":0,""" +
                        """"matchedCountBefore":0,"hrefBefore":"https://chat.z.ai/",""" +
                        """"href":"https://chat.z.ai/"}""",
                ),
            ),
        )
        assertEquals(
            WebBridgeOutcome.Reply("hello"),
            RoomWebBridge.parseOutcome(
                "member-1",
                evaluateJavascriptResult(
                    """{"status":"poll","preset":"glm","member":"member-1",""" +
                        """"href":"https://chat.z.ai/","composerCleared":true,""" +
                        """"userCount":1,"assistantCount":1,"matchedCount":0,""" +
                        """"candidateAnchored":false,"generating":false,""" +
                        """"text":" hello "}""",
                ),
            ),
        )
        assertEquals(
            WebBridgeOutcome.NeedsLogin,
            RoomWebBridge.parseOutcome(
                "member-1",
                evaluateJavascriptResult(
                    """{"status":"login","preset":"glm","member":"member-1"}""",
                ),
            ),
        )
        val error =
            RoomWebBridge.parseOutcome(
                "member-1",
                evaluateJavascriptResult(
                    """{"status":"error","preset":"glm","member":"member-1",""" +
                        """"reason":"composer not found"}""",
                ),
            )
        assertEquals(WebBridgeOutcome.Failed("composer not found"), error)
        // Legacy/unknown statuses, garbage, and null are failures, never replies.
        assertTrue(
            RoomWebBridge.parseOutcome(
                "member-1",
                evaluateJavascriptResult("""{"status":"reply","text":"  "}"""),
            ) is WebBridgeOutcome.Failed,
        )
        assertTrue(RoomWebBridge.parseOutcome("member-1", "not json") is WebBridgeOutcome.Failed)
        assertTrue(RoomWebBridge.parseOutcome("member-1", "null") is WebBridgeOutcome.Failed)
        assertTrue(RoomWebBridge.parseOutcome("member-1", null) is WebBridgeOutcome.Failed)
        assertTrue(
            RoomWebBridge.parseOutcome(
                "member-1",
                evaluateJavascriptResult("""{"status":"surprise"}"""),
            ) is WebBridgeOutcome.Failed,
        )
    }

    @Test
    fun `reply must be stable across polls before it is final`() {
        val tracker = ReplyStabilityTracker(requiredStablePolls = 3)
        assertNull(tracker.offer(""))
        assertNull(tracker.offer("streaming"))
        assertNull(tracker.offer("streaming more"))
        assertNull(tracker.offer("streaming more"))
        assertEquals("streaming more", tracker.offer("streaming more"))
        // A change after stability restarts the count.
        assertNull(tracker.offer("changed"))
    }

    @Test
    fun `web broker redacts the packet and delivers the decision once`() =
        runTest {
            val broker = RoomWebBroker()
            val secret = "ghp_" + "A".repeat(36)
            val waiting =
                async {
                    broker.awaitDecision(
                        PendingWebTask(
                            id = "task-1",
                            roomId = "room-1",
                            memberId = "member-1",
                            memberSlug = "glm",
                            memberName = "GLM",
                            accountProfileId = "profile-1",
                            preset = "glm",
                            kind = HandoffKind.ASK,
                            packet = "packet with $secret inside",
                        ),
                    )
                }
            // Let awaitDecision publish the pending card.
            kotlinx.coroutines.yield()
            val pending = broker.pending.value.single()
            assertFalse(pending.packet.contains(secret))
            assertTrue(pending.redactionCount >= 1)
            broker.decide("task-1", WebTaskDecision.Completed("the reply"))
            assertEquals(WebTaskDecision.Completed("the reply"), waiting.await())
            assertTrue(broker.pending.value.isEmpty())
            // A second decision for a finished task is ignored, not an error.
            broker.decide("task-1", WebTaskDecision.Cancelled)
        }

    @Test
    fun `glm protocol shapes request and parses reply or loud error`() {
        val body = GlmApiProtocol.requestBody("room packet")
        assertTrue(body.contains(GlmApiProtocol.MODEL))
        assertTrue(body.contains("room packet"))
        assertEquals(
            "answer",
            GlmApiProtocol.replyText(
                """{"choices":[{"message":{"role":"assistant","content":" answer "}}]}""",
            ),
        )
        assertNull(GlmApiProtocol.replyText("""{"choices":[]}"""))
        assertNull(GlmApiProtocol.replyText("""{"choices":[{"message":{"content":"  "}}]}"""))
        assertNull(GlmApiProtocol.replyText("not json"))
        val error = GlmApiProtocol.errorMessage(401, """{"error":{"message":"invalid key"}}""")
        assertTrue(error.contains("401"))
        assertTrue(error.contains("invalid key"))
    }

    @Test
    fun `glm client without a key fails loudly and sends nothing`() =
        runTest {
            val client = GlmApiClient()
            val outcome = client.runTurn(apiKey = null, packet = "packet")
            assertTrue(outcome is GlmApiOutcome.Failed)
            assertTrue((outcome as GlmApiOutcome.Failed).reason.contains("no GLM API key"))
            assertTrue(client.runTurn(apiKey = "  ", packet = "packet") is GlmApiOutcome.Failed)
        }
}
