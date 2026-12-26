package com.yugahashimoto.andcode.feature.room

import android.annotation.SuppressLint
import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.yugahashimoto.andcode.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/*
 * Phase 11 web task card: hosts the member's own WebView in the room
 * timeline. The owner signs in by hand in this same window (captcha
 * included, solved by the owner only), taps send, and the in-page bridge
 * ([RoomWebBridge]) types the secret-redacted packet and reads the reply
 * back; the outcome returns through [RoomWebBroker] like a manual import.
 *
 * Isolation, honestly: one WebView per member, and a separate WebView
 * profile per account profile where the device's WebView provider supports
 * multi-profile. Where it does not, cookies/storage are shared app-wide
 * per origin and the card says so. No cookie or token is read, extracted,
 * or stored outside the WebView's own store; the bridge touches only the
 * page DOM. Failure is loud: a wrong page, a login wall after sending, a
 * broken layout, or a reply that never settles fails the turn with the
 * reason — no fake reply, no silent fallback to manual.
 */

private const val POLL_INTERVAL_MILLIS = 2_000L
private const val REPLY_TIMEOUT_MILLIS = 5 * 60 * 1000L

private enum class WebCardPhase { SIGN_IN, WORKING, DECIDED }

@SuppressLint("SetJavaScriptEnabled") // The service chat page needs JS; see file doc.
@Suppress("LongMethod", "CyclomaticComplexMethod") // One card holding the whole web task state.
@Composable
internal fun WebTaskCard(
    task: PendingWebTask,
    onDecide: (WebTaskDecision) -> Unit,
) {
    val preset = WebPresets.byId(task.preset)
    var phase by remember(task.id) { mutableStateOf(WebCardPhase.SIGN_IN) }
    var statusText by remember(task.id) { mutableStateOf<String?>(null) }
    var webView by remember(task.id) { mutableStateOf<WebView?>(null) }
    val scope = rememberCoroutineScope()
    val multiProfile =
        remember {
            WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
        }
    val signInFirst = stringResource(R.string.sod_room_web_signin_first)
    val wrongPage = stringResource(R.string.sod_room_web_wrong_page)

    fun decide(decision: WebTaskDecision) {
        if (phase == WebCardPhase.DECIDED) return
        phase = WebCardPhase.DECIDED
        onDecide(decision)
    }

    DisposableEffect(task.id) {
        onDispose {
            webView?.apply {
                stopLoading()
                destroy()
            }
            webView = null
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.sod_room_web_task_title, task.memberSlug),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = stringResource(R.string.sod_room_web_task_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.sod_room_web_warning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                text =
                    stringResource(
                        if (multiProfile) {
                            R.string.sod_room_web_isolated
                        } else {
                            R.string.sod_room_web_not_isolated
                        },
                    ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (task.redactionCount > 0) {
                Text(
                    text =
                        stringResource(
                            R.string.sod_room_manual_redacted,
                            task.redactionCount,
                            task.redactionKinds,
                        ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (preset == null) {
                Text(
                    text = "Unknown web preset '${task.preset}'; this member cannot run.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                OutlinedButton(onClick = { decide(WebTaskDecision.Failed("unknown web preset '${task.preset}'")) }) {
                    Text(stringResource(R.string.sod_room_manual_cancel))
                }
                return@Column
            }
            AndroidView(
                modifier = Modifier.fillMaxWidth().height(420.dp),
                factory = { context ->
                    WebView(context).apply {
                        layoutParams =
                            ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                            // Separate cookies/storage per account profile,
                            // set before any page loads in this view. The
                            // isFeatureSupported guard stays inline here so
                            // lint sees it guarding setProfile directly.
                            val profileName =
                                "sod-" + task.accountProfileId.filter { it.isLetterOrDigit() || it == '-' }
                            runCatching { WebViewCompat.setProfile(this, profileName) }
                        }
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.setSupportMultipleWindows(true)
                        // Drop the "; wv" WebView marker: several sign-in
                        // flows refuse embedded-WebView user agents outright,
                        // which would make the owner's manual sign-in
                        // impossible. Nothing else about the UA is changed.
                        settings.userAgentString =
                            settings.userAgentString.replace("; wv", "")
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        webViewClient =
                            object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView,
                                    request: WebResourceRequest,
                                ): Boolean {
                                    // Sign-in redirects leave the service host
                                    // (e.g. an identity provider) and must stay
                                    // in this window; only http(s) navigates.
                                    val scheme = request.url.scheme
                                    return scheme != "https" && scheme != "http"
                                }
                            }
                        webChromeClient =
                            object : WebChromeClient() {
                                override fun onCreateWindow(
                                    view: WebView,
                                    isDialog: Boolean,
                                    isUserGesture: Boolean,
                                    resultMsg: Message,
                                ): Boolean {
                                    // OAuth popups load in this same window so
                                    // the owner finishes sign-in visibly here.
                                    val transport = resultMsg.obj as? WebView.WebViewTransport
                                    transport?.webView = view
                                    resultMsg.sendToTarget()
                                    return transport != null
                                }
                            }
                        webView = this
                        loadUrl(preset.startUrl)
                    }
                },
            )
            if (phase == WebCardPhase.WORKING) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    text = statusText ?: stringResource(R.string.sod_room_web_waiting),
                    style = MaterialTheme.typography.bodySmall,
                )
            } else if (statusText != null) {
                Text(
                    text = statusText.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = phase == WebCardPhase.SIGN_IN,
                    onClick = {
                        val view = webView
                        if (view == null) {
                            decide(WebTaskDecision.Failed("the web page could not start on this device"))
                            return@Button
                        }
                        phase = WebCardPhase.WORKING
                        statusText = null
                        scope.launch {
                            runBridge(
                                view = view,
                                preset = preset,
                                packet = task.packet,
                                memberId = task.memberId,
                                onNeedsSignIn = {
                                    phase = WebCardPhase.SIGN_IN
                                    statusText = signInFirst
                                },
                                onWrongPage = {
                                    phase = WebCardPhase.SIGN_IN
                                    statusText = wrongPage
                                },
                                onDecide = ::decide,
                            )
                        }
                    },
                ) {
                    Text(stringResource(R.string.sod_room_web_send))
                }
                OutlinedButton(
                    enabled = phase != WebCardPhase.DECIDED,
                    onClick = { decide(WebTaskDecision.Cancelled) },
                ) {
                    Text(stringResource(R.string.sod_room_manual_cancel))
                }
            }
        }
    }
}

/**
 * Probe → send → poll until the reply text is stable, the page fails, or
 * the reply timeout expires. A login wall before sending hands control
 * back to the owner; after sending it is a loud failure. The bridge only
 * ever runs on the service's own hosts.
 */
@Suppress("ReturnCount", "LongMethod") // Each bridge outcome decides or hands back, loudly.
private suspend fun runBridge(
    view: WebView,
    preset: WebPreset,
    packet: String,
    memberId: String,
    onNeedsSignIn: () -> Unit,
    onWrongPage: () -> Unit,
    onDecide: (WebTaskDecision) -> Unit,
) {
    if (!preset.allowsUrl(view.url.orEmpty())) {
        onWrongPage()
        return
    }
    when (val probe = evaluate(view, RoomWebBridge.probeScript(preset, memberId), memberId)) {
        WebBridgeOutcome.NeedsLogin -> return onNeedsSignIn()
        is WebBridgeOutcome.Failed -> return onDecide(WebTaskDecision.Failed(probe.reason))
        else -> Unit
    }
    when (val sent = evaluate(view, RoomWebBridge.sendScript(preset, memberId, packet), memberId)) {
        WebBridgeOutcome.NeedsLogin -> return onNeedsSignIn()
        is WebBridgeOutcome.Failed -> return onDecide(WebTaskDecision.Failed(sent.reason))
        WebBridgeOutcome.Sent -> Unit
        else ->
            return onDecide(
                WebTaskDecision.Failed("the page did not confirm sending the room message"),
            )
    }
    val stability = ReplyStabilityTracker()
    val deadline = System.currentTimeMillis() + REPLY_TIMEOUT_MILLIS
    while (System.currentTimeMillis() < deadline) {
        delay(POLL_INTERVAL_MILLIS)
        if (!preset.allowsUrl(view.url.orEmpty())) {
            return onDecide(
                WebTaskDecision.Failed("the page left the service chat while waiting for the reply"),
            )
        }
        when (val poll = evaluate(view, RoomWebBridge.pollScript(preset, memberId), memberId)) {
            is WebBridgeOutcome.Reply ->
                stability.offer(poll.text)?.let { final ->
                    return onDecide(WebTaskDecision.Completed(final))
                }
            is WebBridgeOutcome.Pending -> stability.offer(poll.partialText)
            WebBridgeOutcome.NeedsLogin ->
                return onDecide(
                    WebTaskDecision.Failed("the service asked for sign-in again while replying"),
                )
            is WebBridgeOutcome.Failed -> return onDecide(WebTaskDecision.Failed(poll.reason))
            else ->
                return onDecide(
                    WebTaskDecision.Failed("the page bridge answered unexpectedly while waiting"),
                )
        }
    }
    onDecide(
        WebTaskDecision.Failed(
            "no settled reply within ${REPLY_TIMEOUT_MILLIS / 60_000} minutes; nothing was imported",
        ),
    )
}

private suspend fun evaluate(
    view: WebView,
    script: String,
    memberId: String,
): WebBridgeOutcome =
    suspendCancellableCoroutine { continuation ->
        view.evaluateJavascript(script) { raw ->
            if (continuation.isActive) {
                continuation.resume(RoomWebBridge.parseOutcome(memberId, raw))
            }
        }
    }
