package com.yugahashimoto.andcode.feature.room

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/*
 * Phase 11 in-page JavaScript bridge: pure script builders and result
 * parsing, unit-testable on the JVM. The Android side (RoomWebCard) only
 * runs these scripts with evaluateJavascript and feeds the raw result back
 * here.
 *
 * The bridge touches the page DOM only: it finds the chat composer, types
 * the room's secret-redacted packet, clicks send, and reads the last
 * assistant block's text. It never reads cookies, localStorage, tokens, or
 * network traffic — in particular it never wraps `window.fetch` or copies
 * a streamed response; the reply is read from the rendered DOM only, and
 * nothing it returns is trusted: the reply enters the room as untrusted
 * member text.
 *
 * Every script first re-checks, inside the page, that it is running on
 * the preset's exact chat host over https (no userinfo, no non-443 port).
 * The caller checks the WebView URL too, but a redirect between that
 * check and script execution must not move the packet — or the reply
 * read — to another page. Each script is fully synchronous, so there is
 * no gap between the in-page check and the typing/clicking/reading.
 *
 * The packet itself is only ever a script-local variable; it is never
 * stored on `window`, where any page script could read it after the turn.
 * The one piece of cross-script state is the assistant-block baseline
 * count recorded before sending. Polling without that baseline (page
 * reloaded, send never confirmed, stale state cleared by the probe) is
 * an explicit failure, never a fallback to importing whatever assistant
 * block happens to be on the page.
 *
 * Every script answers with one JSON object string:
 *   {"status":"ready"|"sent"|"pending"|"reply"|"login"|"error", ...}
 * A "sent" answer must also carry the page evidence that the submission
 * actually happened ("confirmed"); a bare click is not a send, and the
 * parser rejects an unconfirmed "sent". Anything else — a null result,
 * non-JSON, an unknown status, an empty reply — parses to
 * [WebBridgeOutcome.Failed] with the reason. There is no path from a
 * broken page to an invented reply.
 */

/** What one bridge script run reported, after strict parsing. */
sealed interface WebBridgeOutcome {
    /** The composer is present and usable (probe before sending). */
    data object Ready : WebBridgeOutcome

    /** The packet was typed and the page confirmed the submission. */
    data object Sent : WebBridgeOutcome

    /** Still generating, or no new assistant text yet; keep polling. */
    data class Pending(val partialText: String) : WebBridgeOutcome

    /** A candidate final reply; the caller still checks text stability. */
    data class Reply(val text: String) : WebBridgeOutcome

    /** The page wants a sign-in (or captcha): the owner acts by hand. */
    data object NeedsLogin : WebBridgeOutcome

    /** Loud failure with a human-readable reason; never retried silently. */
    data class Failed(val reason: String) : WebBridgeOutcome
}

object RoomWebBridge {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Page evidence the send script may report in "confirmed" — the only
     * values [parseOutcome] accepts as proof a submission happened. The
     * send script emits exactly these strings; keep the two in sync.
     */
    private val SEND_EVIDENCE =
        setOf("composer-cleared", "user-message", "assistant-started", "generating", "navigated")

    /** Generic composer fallbacks, tried after the preset's own selectors. */
    private val GENERIC_COMPOSER = listOf("textarea", "div[contenteditable='true']", "[role='textbox']")
    private val GENERIC_ASSISTANT =
        listOf("[data-role='assistant']", "[data-message-author-role='assistant']", ".assistant-message")
    private val GENERIC_USER =
        listOf("[data-role='user']", "[data-message-author-role='user']", ".user-message")

    /**
     * Probe script: is this page signed in with a usable composer, or is it
     * a login/captcha wall the owner must clear by hand first? Also clears
     * any stale send baseline, so a later poll can never import a reply
     * from an earlier turn that this probe did not precede.
     */
    fun probeScript(preset: WebPreset): String =
        script(
            preset,
            """
            delete window.__sodBaseline;
            var c = findComposer();
            if (needsLogin()) return out('login');
            if (!c) return out('error', {reason: 'chat composer not found on this page'});
            return out('ready');
            """.trimIndent(),
        )

    /**
     * Send script: remember how many assistant blocks exist (the baseline,
     * kept on window for the poll script), type [packet], trigger send,
     * and report 'sent' only when the page shows evidence the submission
     * actually happened — the composer cleared, a user/assistant block
     * appeared, generation started, or the page navigated to the new
     * conversation on the same chat host. A click that changed nothing
     * is an explicit error (and clears the baseline, so nothing can be
     * imported for this turn), never a hopeful 'sent'.
     *
     * The packet is embedded as a JSON string literal, so quotes,
     * newlines, and markup in room text cannot break out of the script,
     * and it is held only in a script-local variable, never on `window`.
     */
    fun sendScript(
        preset: WebPreset,
        packet: String,
    ): String =
        script(
            preset,
            """
            delete window.__sodBaseline;
            if (needsLogin()) return out('login');
            var packet = ${jsString(packet)};
            if (!packet.trim()) {
              return out('error', {reason: 'the room message was empty; nothing was sent'});
            }
            var c = findComposer();
            if (!c) return out('error', {reason: 'chat composer not found; the page layout may have changed'});
            if (isGenerating()) {
              return out('error', {reason: 'the service is still generating the previous reply; nothing was sent'});
            }
            var baseline = assistantBlocks().length;
            var userBaseline = userBlocks().length;
            var hrefBefore = location.href;
            if (!typeInto(c, packet)) {
              return out('error', {reason: 'could not type the room message into the composer; check the composer before retrying'});
            }
            window.__sodBaseline = baseline;
            var btn = findSend(c);
            var via = 'enter';
            if (btn) {
              via = 'button';
              btn.click();
            } else {
              var ev = new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true});
              c.dispatchEvent(ev);
            }
            var evidence = sendEvidence(c, baseline, userBaseline, hrefBefore);
            if (!evidence) {
              delete window.__sodBaseline;
              return out('error', {reason: 'sending was not confirmed by the page: the composer still holds ' +
                'the message and no reply started; check the page before retrying so the message is not sent twice'});
            }
            return out('sent', {via: via, confirmed: evidence});
            """.trimIndent(),
        )

    /**
     * Poll script: the newest assistant block beyond the send baseline.
     * Reports 'pending' while a stop/generating control is visible or no
     * new block exists yet, else 'reply' with the block's text; the caller
     * requires the text to stay stable across polls before accepting it,
     * so a half-streamed answer is never imported as final.
     *
     * A missing or invalid baseline (the page reloaded between sending
     * and polling, or the send was never confirmed) is an explicit
     * failure: without it there is no way to tell this turn's reply from
     * an older conversation's, so nothing is imported. The baseline is
     * deliberately left in place while polling — the caller's stability
     * check polls repeatedly — and is cleared by the next probe/send.
     */
    fun pollScript(preset: WebPreset): String =
        script(
            preset,
            """
            if (needsLogin()) return out('login');
            var base = window.__sodBaseline;
            if (typeof base !== 'number' || !isFinite(base) || Math.floor(base) !== base || base < 0) {
              return out('error', {reason: 'the send baseline is missing (the page may have reloaded ' +
                'after sending); refusing to import an existing reply'});
            }
            var blocks = assistantBlocks();
            if (blocks.length < base) {
              return out('error', {reason: 'the conversation changed since sending; ' +
                'refusing to import a reply from another conversation'});
            }
            var fresh = blocks.slice(base);
            var last = fresh.length ? fresh[fresh.length - 1] : null;
            var text = last ? (last.innerText || last.textContent || '').trim() : '';
            if (isGenerating() || !text) return out('pending', {text: text});
            return out('reply', {text: text});
            """.trimIndent(),
        )

    /**
     * Parses one evaluateJavascript result. Android hands back a JSON
     * encoding of the script's return value, so a string result arrives
     * double-encoded; both layers are decoded strictly. A "sent" without
     * recognized page evidence in "confirmed" is a failure, not a send.
     */
    @Suppress("ReturnCount") // Strict parse: each bad shape fails with its own reason.
    fun parseOutcome(rawResult: String?): WebBridgeOutcome {
        if (rawResult.isNullOrBlank() || rawResult == "null") {
            return WebBridgeOutcome.Failed("the page bridge returned nothing")
        }
        val inner =
            runCatching {
                val element = json.parseToJsonElement(rawResult)
                (element as? JsonPrimitive)?.contentOrNull ?: rawResult
            }.getOrElse { return WebBridgeOutcome.Failed("the page bridge returned unreadable data") }
        val obj: JsonObject =
            runCatching { json.parseToJsonElement(inner).jsonObject }
                .getOrElse { return WebBridgeOutcome.Failed("the page bridge returned unreadable data") }
        val status = (obj["status"] as? JsonPrimitive)?.contentOrNull
        val text = (obj["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val reason = (obj["reason"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val confirmed = (obj["confirmed"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return when (status) {
            "ready" -> WebBridgeOutcome.Ready
            "sent" ->
                if (confirmed in SEND_EVIDENCE) {
                    WebBridgeOutcome.Sent
                } else {
                    WebBridgeOutcome.Failed("the page did not confirm sending the room message")
                }
            "login" -> WebBridgeOutcome.NeedsLogin
            "pending" -> WebBridgeOutcome.Pending(text)
            "reply" ->
                if (text.isBlank()) {
                    WebBridgeOutcome.Failed("the service reply was empty; nothing was imported")
                } else {
                    WebBridgeOutcome.Reply(text.trim())
                }
            "error" ->
                WebBridgeOutcome.Failed(reason.ifBlank { "the page bridge reported an unknown error" })
            else -> WebBridgeOutcome.Failed("the page bridge reported an unknown status")
        }
    }

    /** A JSON string literal safe to embed in a script (also escapes `</`). */
    fun jsString(value: String): String =
        Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(value))
            .replace("</", "<\\/")

    private fun selectorArray(selectors: List<String>): String = selectors.joinToString(prefix = "[", postfix = "]") { jsString(it) }

    /**
     * Shared helpers plus [body], wrapped so any throw becomes an error
     * status. The origin gate runs before [body] in every script: exact
     * preset chat host, https only, no userinfo, no non-443 port.
     */
    @Suppress("LongMethod") // One shared JS helper block plus the callers body.
    private fun script(
        preset: WebPreset,
        body: String,
    ): String {
        val composer = selectorArray(preset.composerSelectors + GENERIC_COMPOSER)
        val send = selectorArray(preset.sendSelectors)
        val assistant = selectorArray(preset.assistantSelectors + GENERIC_ASSISTANT)
        val user = selectorArray(GENERIC_USER)
        val hosts = selectorArray(preset.allowedHosts.map { it.lowercase() }.sorted())
        return """
            (function() {
              function out(status, extra) {
                var o = {status: status};
                if (extra) { for (var k in extra) o[k] = extra[k]; }
                return JSON.stringify(o);
              }
              // Drop state an older bridge version may have left on window
              // (the packet and any captured stream text). This bridge is
              // DOM-only: it never wraps fetch and never stores the packet
              // or a reply on window.
              delete window.__sodPacket;
              delete window.__sodStreamText;
              delete window.__sodStreamDone;
              delete window.__sodHooked;
              var allowedHosts = $hosts;
              function originOk() {
                return location.protocol === 'https:' &&
                  !location.username && !location.password &&
                  (!location.port || location.port === '443') &&
                  allowedHosts.indexOf((location.hostname || '').toLowerCase()) >= 0;
              }
              if (!originOk()) {
                return out('error', {reason: 'the page is not on the service chat host over https; ' +
                  'nothing was typed or read'});
              }
              function visible(el) {
                if (!el) return false;
                var r = el.getBoundingClientRect();
                return r.width > 0 && r.height > 0;
              }
              function firstVisible(selectors) {
                for (var i = 0; i < selectors.length; i++) {
                  var nodes = document.querySelectorAll(selectors[i]);
                  for (var j = 0; j < nodes.length; j++) {
                    if (visible(nodes[j])) return nodes[j];
                  }
                }
                return null;
              }
              function blocksFor(selectors) {
                for (var i = 0; i < selectors.length; i++) {
                  var nodes = document.querySelectorAll(selectors[i]);
                  if (nodes.length) return Array.prototype.slice.call(nodes);
                }
                return [];
              }
              function findComposer() { return firstVisible($composer); }
              function assistantBlocks() { return blocksFor($assistant); }
              function userBlocks() { return blocksFor($user); }
              function needsLogin() {
                var url = location.href.toLowerCase();
                if (url.indexOf('/login') >= 0 || url.indexOf('/signin') >= 0 ||
                    url.indexOf('/sign-in') >= 0 || url.indexOf('/auth') >= 0) return true;
                if (document.querySelector("input[type='password']")) return true;
                return false;
              }
              function isGenerating() {
                var buttons = document.querySelectorAll('button');
                for (var i = 0; i < buttons.length; i++) {
                  var label = (buttons[i].getAttribute('aria-label') || '').toLowerCase();
                  if (visible(buttons[i]) &&
                      (label.indexOf('stop') >= 0 || label.indexOf('停止') >= 0)) return true;
                }
                return false;
              }
              function composerText(el) {
                if (!el) return '';
                if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') return el.value || '';
                return el.innerText || el.textContent || '';
              }
              // Evidence the page actually accepted the submission, checked
              // synchronously right after the click/Enter: a bare click that
              // changed nothing returns '' and the send fails loudly.
              function sendEvidence(composer, baseline, userBaseline, hrefBefore) {
                if (needsLogin()) return '';
                var current = document.contains(composer) ? composer : findComposer();
                if (current && composerText(current).trim() === '') return 'composer-cleared';
                if (userBlocks().length > userBaseline) return 'user-message';
                if (assistantBlocks().length > baseline) return 'assistant-started';
                if (isGenerating()) return 'generating';
                if (location.href !== hrefBefore && originOk()) return 'navigated';
                return '';
              }
              function typeInto(el, text) {
                el.focus();
                if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') {
                  var proto = el.tagName === 'TEXTAREA'
                    ? window.HTMLTextAreaElement.prototype
                    : window.HTMLInputElement.prototype;
                  var setter = Object.getOwnPropertyDescriptor(proto, 'value').set;
                  setter.call(el, text);
                  el.dispatchEvent(new Event('input', {bubbles: true}));
                  el.dispatchEvent(new Event('change', {bubbles: true}));
                  return el.value === text;
                }
                document.execCommand('selectAll', false, null);
                var inserted = document.execCommand('insertText', false, text);
                if (!inserted) {
                  el.textContent = text;
                  el.dispatchEvent(new InputEvent('input', {bubbles: true, data: text}));
                }
                return (el.innerText || el.textContent || '').indexOf(text.substring(0, 40)) >= 0;
              }
              function findSend(composer) {
                var preset = firstVisible($send);
                if (preset && !preset.disabled) return preset;
                var buttons = document.querySelectorAll('button');
                var words = ['send', '发送', 'إرسال', 'submit'];
                for (var i = 0; i < buttons.length; i++) {
                  var b = buttons[i];
                  if (!visible(b) || b.disabled) continue;
                  var label = ((b.getAttribute('aria-label') || '') + ' ' +
                    (b.getAttribute('title') || '')).toLowerCase();
                  for (var w = 0; w < words.length; w++) {
                    if (label.indexOf(words[w]) >= 0) return b;
                  }
                }
                var form = composer.closest ? composer.closest('form') : null;
                if (form) {
                  var submit = form.querySelector("button[type='submit']");
                  if (submit && visible(submit) && !submit.disabled) return submit;
                }
                return null;
              }
              try {
            $body
              } catch (e) {
                return out('error', {reason: 'page bridge error: ' + (e && e.message ? e.message : e)});
              }
            })();
            """.trimIndent()
    }
}

/**
 * Decides when a streamed web reply is final: the same non-blank text seen
 * on [requiredStablePolls] consecutive polls. Any change restarts the
 * count, so a still-streaming answer is never accepted early; the caller
 * owns the overall timeout and fails loudly when it expires.
 */
class ReplyStabilityTracker(
    private val requiredStablePolls: Int = 3,
) {
    private var lastText: String = ""
    private var stablePolls: Int = 0

    init {
        require(requiredStablePolls > 0) { "requiredStablePolls must be positive" }
    }

    /** Feeds one poll's text; returns the final reply once stable, else null. */
    fun offer(text: String): String? {
        val candidate = text.trim()
        if (candidate.isEmpty()) {
            lastText = ""
            stablePolls = 0
            return null
        }
        if (candidate == lastText) {
            stablePolls++
        } else {
            lastText = candidate
            stablePolls = 1
        }
        return candidate.takeIf { stablePolls >= requiredStablePolls }
    }
}
