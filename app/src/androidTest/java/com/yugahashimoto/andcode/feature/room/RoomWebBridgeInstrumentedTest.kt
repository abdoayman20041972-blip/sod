package com.yugahashimoto.andcode.feature.room

import android.view.View
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The bridge scripts executed for real in a WebView against a fake chat
 * DOM served from the preset's https origin (no network, no account):
 * the unique turn marker is typed, matched, and anchored; navigating
 * to an older, longer conversation imports nothing; a click that only
 * clears the composer confirms nothing; and a marker already on the
 * page refuses the send before anything is typed.
 */
@RunWith(AndroidJUnit4::class)
class RoomWebBridgeInstrumentedTest {
    @Test
    fun sendAndPollAgainstFakeDomThenOldConversationImportsNothing() {
        val webView = createWebView()
        try {
            loadPage(webView, "https://chat.z.ai/", fakePage(RENDER_REPLY))
            val sent =
                evaluate(
                    webView,
                    RoomWebBridge.sendScript(WebPresets.GLM, MEMBER, "hello room\nbody"),
                )
            assertEquals(WebBridgeOutcome.Sent, RoomWebBridge.parseOutcome(MEMBER, sent))
            val poll = evaluate(webView, RoomWebBridge.pollScript(WebPresets.GLM, MEMBER))
            assertEquals(
                WebBridgeOutcome.Reply("fake reply"),
                RoomWebBridge.parseOutcome(MEMBER, poll),
            )

            // The owner opens an older, longer conversation while the
            // turn is armed: no block carries this turn's marker, so
            // the poll pends and its reply is never imported.
            val oldBlocks =
                (1..4).joinToString("") { index ->
                    "<div data-role=\"user\">hello room old $index</div>" +
                        "<div class=\"chat-assistant\">old reply $index</div>"
                }
            loadPage(webView, "https://chat.z.ai/c/old-longer", fakePage(RENDER_REPLY, oldBlocks))
            val oldPoll = evaluate(webView, RoomWebBridge.pollScript(WebPresets.GLM, MEMBER))
            assertEquals(
                WebBridgeOutcome.Pending(""),
                RoomWebBridge.parseOutcome(MEMBER, oldPoll),
            )
        } finally {
            destroy(webView)
        }
    }

    @Test
    fun composerClearedAloneDoesNotConfirm() {
        val webView = createWebView()
        try {
            loadPage(webView, "https://chat.z.ai/", fakePage("ta.value = '';"))
            val member = "instrumented-clear-only"
            val sent =
                evaluate(
                    webView,
                    RoomWebBridge.sendScript(WebPresets.GLM, member, "hello room\nbody"),
                )
            assertEquals(WebBridgeOutcome.Sent, RoomWebBridge.parseOutcome(member, sent))
            val poll = evaluate(webView, RoomWebBridge.pollScript(WebPresets.GLM, member))
            assertEquals(
                WebBridgeOutcome.Pending(""),
                RoomWebBridge.parseOutcome(member, poll),
            )
        } finally {
            destroy(webView)
        }
    }

    @Test
    fun markerAlreadyOnPageRefusesTheSend() {
        val webView = createWebView()
        try {
            val member = "instrumented-pre-existing"
            val sendScript = RoomWebBridge.sendScript(WebPresets.GLM, member, "hello room")
            val marker =
                Regex("""\[sod-turn:[0-9a-fA-F-]{36}\]""").find(sendScript)?.value
            assertTrue(marker != null)
            val blocks = "<div data-role=\"user\">earlier $marker</div>"
            loadPage(webView, "https://chat.z.ai/", fakePage(RENDER_REPLY, blocks))
            val outcome = RoomWebBridge.parseOutcome(member, evaluate(webView, sendScript))
            assertTrue(outcome is WebBridgeOutcome.Failed)
            assertTrue(
                (outcome as WebBridgeOutcome.Failed).reason
                    .contains("unique turn marker was already present"),
            )
            // Nothing was typed into the composer.
            assertEquals(
                "\"\"",
                evaluate(webView, "document.getElementById('chat-input').value"),
            )
        } finally {
            destroy(webView)
        }
    }

    private fun fakePage(
        onSendJs: String,
        blocksHtml: String = "",
    ): String =
        """
        <html><head><style>
        textarea { width: 300px; height: 60px; }
        button { width: 80px; height: 40px; }
        div { width: 300px; }
        </style></head><body>
        <div id="blocks">$blocksHtml</div>
        <textarea id="chat-input"></textarea>
        <button id="send" aria-label="Send">Send</button>
        <script>
        document.getElementById('send').addEventListener('click', function() {
          var ta = document.getElementById('chat-input');
          $onSendJs
        });
        </script></body></html>
        """.trimIndent()

    private fun createWebView(): WebView {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val reference = AtomicReference<WebView>()
        instrumentation.runOnMainSync {
            val webView = WebView(instrumentation.targetContext)
            webView.settings.javaScriptEnabled = true
            webView.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            )
            webView.layout(0, 0, 1080, 1920)
            reference.set(webView)
        }
        return reference.get()
    }

    private fun loadPage(
        webView: WebView,
        baseUrl: String,
        html: String,
    ) {
        val loaded = CountDownLatch(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            webView.webViewClient =
                object : WebViewClient() {
                    override fun onPageFinished(
                        view: WebView?,
                        url: String?,
                    ) {
                        loaded.countDown()
                    }
                }
            webView.loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null)
        }
        assertTrue("page did not finish loading", loaded.await(15, TimeUnit.SECONDS))
    }

    private fun evaluate(
        webView: WebView,
        script: String,
    ): String? {
        val done = CountDownLatch(1)
        val reference = AtomicReference<String?>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            webView.evaluateJavascript(script) { value ->
                reference.set(value)
                done.countDown()
            }
        }
        assertTrue("script did not answer", done.await(15, TimeUnit.SECONDS))
        return reference.get()
    }

    private fun destroy(webView: WebView) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { webView.destroy() }
    }

    private companion object {
        const val MEMBER = "instrumented-1"
        const val RENDER_REPLY =
            "var u = document.createElement('div');" +
                "u.setAttribute('data-role', 'user'); u.textContent = ta.value;" +
                "document.getElementById('blocks').appendChild(u);" +
                "var a = document.createElement('div');" +
                "a.className = 'chat-assistant'; a.textContent = 'fake reply';" +
                "document.getElementById('blocks').appendChild(a); ta.value = '';"
    }
}
