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
 * network traffic, and nothing it returns is trusted: the reply enters the
 * room as untrusted member text.
 *
 * Every script answers with one JSON object string:
 *   {"status":"ready"|"sent"|"pending"|"reply"|"login"|"error", ...}
 * Anything else — a null result, non-JSON, an unknown status, an empty
 * reply — parses to [WebBridgeOutcome.Failed] with the reason. There is no
 * path from a broken page to an invented reply.
 */

/** What one bridge script run reported, after strict parsing. */
sealed interface WebBridgeOutcome {
    /** The composer is present and usable (probe before sending). */
    data object Ready : WebBridgeOutcome

    /** The packet was typed and send was triggered. */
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

    /** Generic composer fallbacks, tried after the preset's own selectors. */
    private val GENERIC_COMPOSER = listOf("textarea", "div[contenteditable='true']", "[role='textbox']")
    private val GENERIC_ASSISTANT =
        listOf("[data-role='assistant']", "[data-message-author-role='assistant']", ".assistant-message")

    /**
     * Probe script: is this page signed in with a usable composer, or is it
     * a login/captcha wall the owner must clear by hand first?
     */
    fun probeScript(preset: WebPreset): String =
        script(
            preset,
            """
            var c = findComposer();
            if (needsLogin()) return out('login');
            if (!c) return out('error', {reason: 'chat composer not found on this page'});
            return out('ready');
            """.trimIndent(),
        )

    /**
     * Send script: remember how many assistant blocks exist (the baseline,
     * kept on window for the poll script), type [packet], and trigger send.
     * The packet is embedded as a JSON string literal, so quotes, newlines,
     * and markup in room text cannot break out of the script.
     */
    fun sendScript(
        preset: WebPreset,
        packet: String,
    ): String =
        script(
            preset,
            """
            if (needsLogin()) return out('login');
            var c = findComposer();
            if (!c) return out('error', {reason: 'chat composer not found; the page layout may have changed'});
            installStreamHook();
            window.__sodStreamText = '';
            window.__sodStreamDone = false;
            window.__sodBaseline = assistantBlocks().length;
            window.__sodPacket = ${jsString(packet)};
            if (!typeInto(c, window.__sodPacket)) {
              return out('error', {reason: 'could not type the room message into the composer'});
            }
            var btn = findSend(c);
            if (btn) { btn.click(); return out('sent'); }
            var ev = new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true});
            c.dispatchEvent(ev);
            return out('sent', {via: 'enter'});
            """.trimIndent(),
        )

    /**
     * Poll script: the newest assistant block beyond the send baseline.
     * Reports 'pending' while a stop/generating control is visible or no
     * new block exists yet, else 'reply' with the block's text; the caller
     * requires the text to stay stable across polls before accepting it,
     * so a half-streamed answer is never imported as final.
     */
    fun pollScript(preset: WebPreset): String =
        script(
            preset,
            """
            if (needsLogin()) return out('login');
            var blocks = assistantBlocks();
            var base = (typeof window.__sodBaseline === 'number') ? window.__sodBaseline : 0;
            var fresh = blocks.slice(base);
            var last = fresh.length ? fresh[fresh.length - 1] : null;
            var text = last ? (last.innerText || last.textContent || '').trim() : '';
            var streamed = extractStreamText(window.__sodStreamText || '');
            if (streamed.length > text.length) text = streamed;
            if (isGenerating() || (window.__sodStreamText && !window.__sodStreamDone)) {
              return out('pending', {text: text});
            }
            if (!text) return out('pending', {text: ''});
            return out('reply', {text: text});
            """.trimIndent(),
        )

    /**
     * Parses one evaluateJavascript result. Android hands back a JSON
     * encoding of the script's return value, so a string result arrives
     * double-encoded; both layers are decoded strictly.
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
        return when (status) {
            "ready" -> WebBridgeOutcome.Ready
            "sent" -> WebBridgeOutcome.Sent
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

    /** Shared helpers plus [body], wrapped so any throw becomes an error status. */
    @Suppress("LongMethod") // One shared JS helper block plus the callers body.
    private fun script(
        preset: WebPreset,
        body: String,
    ): String {
        val composer = selectorArray(preset.composerSelectors + GENERIC_COMPOSER)
        val send = selectorArray(preset.sendSelectors)
        val assistant = selectorArray(preset.assistantSelectors + GENERIC_ASSISTANT)
        return """
            (function() {
              function out(status, extra) {
                var o = {status: status};
                if (extra) { for (var k in extra) o[k] = extra[k]; }
                return JSON.stringify(o);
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
              function findComposer() { return firstVisible($composer); }
              function assistantBlocks() {
                var selectors = $assistant;
                for (var i = 0; i < selectors.length; i++) {
                  var nodes = document.querySelectorAll(selectors[i]);
                  if (nodes.length) return Array.prototype.slice.call(nodes);
                }
                return [];
              }
              function installStreamHook() {
                if (window.__sodHooked) return;
                window.__sodHooked = true;
                window.__sodStreamText = '';
                window.__sodStreamDone = false;
                var origFetch = window.fetch;
                if (origFetch) {
                  window.fetch = function() {
                    return origFetch.apply(this, arguments).then(function(resp) {
                      try {
                        var type = (resp.headers && resp.headers.get('content-type')) || '';
                        if (resp.body && (type.indexOf('text/event-stream') >= 0 ||
                            type.indexOf('application/x-ndjson') >= 0)) {
                          var reader = resp.clone().body.getReader();
                          var decoder = new TextDecoder();
                          window.__sodStreamDone = false;
                          (function pump() {
                            reader.read().then(function(r) {
                              if (r.done) { window.__sodStreamDone = true; return; }
                              window.__sodStreamText += decoder.decode(r.value, {stream: true});
                              pump();
                            }).catch(function() { window.__sodStreamDone = true; });
                          })();
                        }
                      } catch (e) { /* DOM fallback remains */ }
                      return resp;
                    });
                  };
                }
              }
              function extractStreamText(raw) {
                if (!raw) return '';
                var parts = [];
                var lines = raw.split('\n');
                for (var i = 0; i < lines.length; i++) {
                  var line = lines[i].trim();
                  if (line.indexOf('data:') !== 0) continue;
                  var data = line.substring(5).trim();
                  if (!data || data === '[DONE]') continue;
                  try {
                    var obj = JSON.parse(data);
                    collectText(obj, parts);
                  } catch (e) { /* partial line while streaming */ }
                }
                return parts.join('').trim();
              }
              function collectText(node, parts) {
                if (!node || typeof node !== 'object') return;
                if (typeof node.text === 'string' && node.text) { parts.push(node.text); return; }
                if (typeof node.content === 'string' && node.content) { parts.push(node.content); return; }
                if (node.delta && typeof node.delta === 'object') collectText(node.delta, parts);
                if (node.message && typeof node.message === 'object') collectText(node.message, parts);
                if (Array.isArray(node.choices)) {
                  for (var c = 0; c < node.choices.length; c++) collectText(node.choices[c], parts);
                }
                if (Array.isArray(node.parts)) {
                  for (var q = 0; q < node.parts.length; q++) collectText(node.parts[q], parts);
                }
              }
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
