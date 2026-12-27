package com.yugahashimoto.andcode.feature.room

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/*
 * Phase 11 in-page JavaScript bridge: pure script builders and result
 * parsing, unit-testable on the JVM. The Android side (RoomWebCard) only
 * runs these scripts with evaluateJavascript and feeds the raw result back
 * here.
 *
 * The bridge touches the page DOM only: it finds the chat composer, types
 * the room's secret-redacted packet, clicks send, and reads the reply
 * block's text. It never reads cookies, localStorage, tokens, or network
 * traffic — in particular it never wraps `window.fetch` or copies a
 * streamed response; the reply is read from the rendered DOM only, and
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
 * Sending is two-phase, because a chat page renders asynchronously and
 * often navigates to the new conversation after the click:
 *   1. The send script types, clicks exactly once, and answers
 *      "dispatched" with the pre-click baselines (assistant/user block
 *      counts, URL) plus any evidence already visible in that same tick.
 *      No evidence yet is NOT a failed send — the submission usually
 *      lands a tick later — and the click is never repeated, so the
 *      packet cannot be sent twice by a retry of this phase.
 *   2. Poll scripts return raw DOM observations and [WebTurnTracker]
 *      (Kotlin, in RoomWebMember.kt) confirms the submission from
 *      repeated polls under a deadline. Only a confirmed turn may yield
 *      a reply; an unconfirmed dispatch fails loudly at the deadline.
 *
 * All turn state — baselines, pre-send URL, turn marker, confirmation
 * — lives in Kotlin, keyed by member id (two members may share one
 * preset and must never share a tracker), and is passed into each poll
 * script. Each send generates a unique turn id (a UUID) and appends
 * its marker, `[sod-turn:<id>]`, to the end of the packet actually
 * typed into the page, so the marker is visible in the service
 * conversation as the last line of our user message. Matching is on
 * that unique marker, never on a static first-line snippet: a snippet
 * repeats across turns, so a slow-rendering second turn could anchor
 * on the previous turn's user block and import its reply, and an older,
 * longer conversation opened while waiting could out-count the
 * baseline and be imported the same way. The send script verifies the
 * marker is absent from the page before typing and refuses to send if
 * it is already there, so a later marker match can only be this turn.
 * Nothing is kept on the page's `window`, where navigation would
 * destroy it (the old `window.__sodBaseline` design: a navigated page
 * lost the baseline and the poll failed, and a stale count could slice
 * another conversation's blocks). After navigation the counts are
 * invalid anyway: the poll script then only offers a reply anchored
 * after our own rendered user message, and the tracker refuses to
 * import anything it cannot verify that way.
 *
 * Every script answers with one JSON object string carrying its preset
 * and member ids: {"status":"ready"|"dispatched"|"poll"|"login"|"error",
 * ...}. [parseOutcome] is told which member the result must belong to
 * and refuses — without touching that member's state — a result naming
 * another member, so one member's page can never confirm, clear, or
 * import into another member's turn.
 * Anything else — a null result, non-JSON, an unknown status (including
 * the old bare "sent"), a dispatched answer without valid baselines, a
 * poll with no armed turn — parses to [WebBridgeOutcome.Failed] with the
 * reason. There is no path from a broken page to an invented reply.
 */

/** What one bridge script run reported, after strict parsing. */
sealed interface WebBridgeOutcome {
    /** The composer is present and usable (probe before sending). */
    data object Ready : WebBridgeOutcome

    /**
     * The packet was typed and the send click dispatched exactly once.
     * This is not yet proof of submission: confirmation happens in the
     * poll phase ([WebTurnTracker]), which fails the turn loudly if the
     * page never shows evidence — and no reply is imported before that.
     */
    data object Sent : WebBridgeOutcome

    /** Still confirming/generating, or no new assistant text yet. */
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
     * Page evidence the send script may report in the click tick — the
     * only values [parseOutcome] accepts there. A bare URL change is
     * deliberately absent: navigation alone proves nothing about this
     * packet, and it invalidates the baseline counts, so a navigated
     * dispatch must still be confirmed by our rendered user message in
     * the poll phase. A cleared composer is absent for the same reason:
     * the owner or the page can clear it without this packet ever being
     * submitted, so it never confirms a send on its own. Keep in sync
     * with the send script's sendEvidence.
     */
    private val SEND_EVIDENCE =
        setOf("user-message", "assistant-started", "generating")

    /** Generic composer fallbacks, tried after the preset's own selectors. */
    private val GENERIC_COMPOSER = listOf("textarea", "div[contenteditable='true']", "[role='textbox']")
    private val GENERIC_ASSISTANT =
        listOf("[data-role='assistant']", "[data-message-author-role='assistant']", ".assistant-message")
    private val GENERIC_USER =
        listOf("[data-role='user']", "[data-message-author-role='user']", ".user-message")

    /**
     * Armed turns and not-yet-dispatched sends, by member id.
     * Kotlin-side on purpose: page state does not survive navigation.
     * Keying by member (not preset) keeps two members on the same
     * service — each with its own WebView/account — from sharing or
     * clearing each other's baseline, turn marker, and confirmation.
     */
    private val trackers = ConcurrentHashMap<String, WebTurnTracker>()
    private val pendingSends = ConcurrentHashMap<String, PendingSend>()

    /** A send script built for [memberId], awaiting its dispatched answer. */
    private data class PendingSend(val presetId: String, val turnMarker: String)

    /**
     * Probe script: is this page signed in with a usable composer, or is it
     * a login/captcha wall the owner must clear by hand first? Parsing a
     * probe outcome clears any stale turn for this member (only this
     * member), so a later poll can never import a reply from an earlier
     * turn this probe did not precede.
     */
    fun probeScript(
        preset: WebPreset,
        memberId: String,
    ): String {
        requireMemberId(memberId)
        return script(
            preset,
            memberId,
            """
            var c = findComposer();
            if (needsLogin()) return out('login');
            if (!c) return out('error', {reason: 'chat composer not found on this page'});
            return out('ready');
            """.trimIndent(),
        )
    }

    /**
     * Send script (phase one): remember the pre-click baselines, type
     * [packet], click send exactly once, and answer 'dispatched' with the
     * baselines, the pre-send URL, and whatever evidence is already
     * visible in the click tick (possibly none — rendering is async).
     * Confirmation is phase two, in the poll loop; this script never
     * clicks twice and never declares the send failed merely because the
     * page had not reacted yet, which is what made retries double-send.
     *
     * The packet is embedded as a JSON string literal, so quotes,
     * newlines, and markup in room text cannot break out of the script,
     * and it is held only in a script-local variable, never on `window`.
     * A fresh UUID turn id is generated here, in Kotlin; its marker
     * (`[sod-turn:<id>]`) is appended to the end of the text actually
     * typed, so it appears in the service conversation as the last line
     * of our user message, and is kept in Kotlin for recognizing that
     * user block after a possible navigation. If the marker is somehow
     * already on the page before typing, the script refuses to send:
     * a pre-existing match would make every later confirmation a lie.
     */
    fun sendScript(
        preset: WebPreset,
        memberId: String,
        packet: String,
    ): String {
        requireMemberId(memberId)
        trackers.remove(memberId)
        val turnMarker = WebTurnTracker.turnMarker(UUID.randomUUID().toString())
        pendingSends[memberId] = PendingSend(presetId = preset.id, turnMarker = turnMarker)
        return script(
            preset,
            memberId,
            """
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
            var marker = ${jsString(turnMarker)};
            var matchedCountBefore = matchedUsers(marker).length;
            if (matchedCountBefore > 0) {
              return out('error', {reason: 'the unique turn marker was already present on ' +
                'this page before sending; nothing was sent, so no reply can be ' +
                'confirmed against it'});
            }
            var hrefBefore = location.href;
            // The marker rides at the end of the typed packet and is
            // visible in the service conversation; that is what lets a
            // later poll prove this turn's message rendered.
            var typedPacket = packet + '\n\n' + marker;
            if (!typeInto(c, typedPacket)) {
              return out('error', {reason: 'could not type the room message into the composer; check the composer before retrying'});
            }
            var btn = findSend(c);
            var via = 'enter';
            if (btn) {
              via = 'button';
              btn.click();
            } else {
              var ev = new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true});
              c.dispatchEvent(ev);
            }
            var evidence = sendEvidence(baseline, marker, matchedCountBefore);
            return out('dispatched', {via: via, evidence: evidence, baseline: baseline,
              userBaseline: userBaseline, matchedCountBefore: matchedCountBefore,
              hrefBefore: hrefBefore, href: location.href});
            """.trimIndent(),
        )
    }

    /**
     * Poll script (phase two): one raw DOM observation for the armed
     * turn, with the Kotlin-held baselines, pre-send URL, and unique
     * turn marker passed in — nothing is read from `window`, so the script
     * works unchanged after a reload or navigation. The candidate reply
     * is the newest assistant block beyond the baseline on the original
     * page, or, once our user message is found rendered, the assistant
     * block anchored after it (the only safe candidate after navigation,
     * where the old counts mean nothing). [WebTurnTracker] decides what
     * the observation means; this script imports nothing by itself.
     *
     * With no armed turn (poll without a dispatch, or state cleared by a
     * probe/failure) the script is an explicit error: without a baseline
     * there is no way to tell this turn's reply from an older
     * conversation's, so nothing is imported.
     */
    fun pollScript(
        preset: WebPreset,
        memberId: String,
    ): String {
        requireMemberId(memberId)
        val tracker = trackers[memberId]
        if (tracker == null || tracker.presetId != preset.id) {
            return script(
                preset,
                memberId,
                """
                return out('error', {reason: 'the send baseline is missing (no dispatched ' +
                  'send is being tracked for this member); refusing to import an existing reply'});
                """.trimIndent(),
            )
        }
        return script(
            preset,
            memberId,
            """
            if (needsLogin()) return out('login');
            var baseline = ${tracker.assistantBaseline};
            var matchedCountBefore = ${tracker.matchedCountBefore};
            var hrefBefore = ${jsString(tracker.hrefBefore)};
            var marker = ${jsString(tracker.turnMarker)};
            var users = userBlocks();
            var assistants = assistantBlocks();
            var matchedList = matchedUsers(marker);
            var matchedCount = matchedList.length;
            var matched = matchedCount ? matchedList[matchedCount - 1] : null;
            // Fresh for this turn only: the marker is unique to this
            // turn and was verified absent before the send, so a match
            // is our rendered message wherever it appears. An older
            // conversation opened while waiting matches zero times.
            var freshMatched = matchedCount > matchedCountBefore;
            var navigated = location.href !== hrefBefore;
            var candidate = '';
            var candidateAnchored = false;
            if (freshMatched && matched) {
              candidate = anchoredAssistantText(matched);
              candidateAnchored = true;
            } else if (!navigated && assistants.length >= baseline) {
              var fresh = assistants.slice(baseline);
              candidate = fresh.length ? blockText(fresh[fresh.length - 1]).trim() : '';
            }
            var composer = findComposer();
            return out('poll', {href: location.href,
              composerCleared: !!composer && composerText(composer).trim() === '',
              userCount: users.length, assistantCount: assistants.length,
              matchedCount: matchedCount, candidateAnchored: candidateAnchored,
              generating: isGenerating(), text: candidate});
            """.trimIndent(),
        )
    }

    /**
     * Parses one evaluateJavascript result and advances the turn state.
     * Android hands back a JSON encoding of the script's return value, so
     * a string result arrives double-encoded; both layers are decoded
     * strictly. A "dispatched" answer arms the tracker only with valid
     * baselines and a pending turn marker from [sendScript]; a "poll"
     * observation is decided by the tracker, so an unconfirmed dispatch
     * can only pend until its deadline and then fail — never import.
     */
    @Suppress("ReturnCount") // Strict parse: each bad shape fails with its own reason.
    fun parseOutcome(
        memberId: String,
        rawResult: String?,
    ): WebBridgeOutcome {
        if (memberId.isBlank()) {
            return WebBridgeOutcome.Failed("the page bridge result has no member to belong to")
        }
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
        val status = obj.stringField("status")
        val presetId = obj.stringField("preset")
        if (presetId.isBlank() || obj.stringField("member") != memberId) {
            // Another member's page (or a page inventing fields) must not
            // confirm, clear, or import into this member's turn.
            return WebBridgeOutcome.Failed(
                "the page bridge result does not belong to this member; refusing to use it",
            )
        }
        return when (status) {
            "ready" -> {
                clearTurn(memberId)
                WebBridgeOutcome.Ready
            }
            "login" -> {
                clearTurn(memberId)
                WebBridgeOutcome.NeedsLogin
            }
            "error" -> {
                clearTurn(memberId)
                WebBridgeOutcome.Failed(
                    obj.stringField("reason").ifBlank { "the page bridge reported an unknown error" },
                )
            }
            "dispatched" -> parseDispatched(memberId, presetId, obj)
            "poll" -> parsePoll(memberId, presetId, obj)
            else -> WebBridgeOutcome.Failed("the page bridge reported an unknown status")
        }
    }

    /** Arms the tracker from a dispatched answer, or fails loudly. */
    @Suppress("ReturnCount", "ComplexCondition") // Each malformed field refuses the dispatch.
    private fun parseDispatched(
        memberId: String,
        presetId: String,
        obj: JsonObject,
    ): WebBridgeOutcome {
        val pending = pendingSends[memberId]
        if (pending == null || pending.presetId != presetId) {
            return WebBridgeOutcome.Failed(
                "the page reported a send this bridge did not dispatch for this member; " +
                    "refusing to track it",
            )
        }
        pendingSends.remove(memberId)
        val baseline = obj.intField("baseline")
        val userBaseline = obj.intField("userBaseline")
        val matchedCountBefore = obj.intField("matchedCountBefore")
        val hrefBefore = obj.stringField("hrefBefore")
        val href = obj.stringField("href")
        val evidence = obj.stringField("evidence")
        if (matchedCountBefore != null && matchedCountBefore > 0) {
            // The unique marker was already on the page before this
            // send, so no later match could prove this turn rendered.
            // Fail explicitly instead of arming a tracker that would
            // confirm against somebody else's block.
            return WebBridgeOutcome.Failed(
                "the unique turn marker was already present on the page before " +
                    "sending; refusing to confirm or import a reply against it",
            )
        }
        if (baseline == null || baseline < 0 || userBaseline == null || userBaseline < 0 ||
            matchedCountBefore == null || matchedCountBefore < 0 ||
            hrefBefore.isBlank() || href.isBlank() ||
            (evidence.isNotEmpty() && evidence !in SEND_EVIDENCE)
        ) {
            return WebBridgeOutcome.Failed(
                "the page did not report a valid send baseline; refusing to import a reply",
            )
        }
        trackers[memberId] =
            WebTurnTracker(
                memberId = memberId,
                presetId = presetId,
                baseline =
                    WebTurnBaseline(
                        assistantBaseline = baseline,
                        userBaseline = userBaseline,
                        matchedCountBefore = matchedCountBefore,
                        hrefBefore = hrefBefore,
                        turnMarker = pending.turnMarker,
                    ),
                dispatchedAtMillis = System.currentTimeMillis(),
                initiallyConfirmed = evidence.isNotEmpty(),
                initiallyNavigated = href != hrefBefore,
            )
        return WebBridgeOutcome.Sent
    }

    /** Decides one poll observation through the armed tracker. */
    @Suppress("ComplexCondition") // Every unreadable poll field refuses the import.
    private fun parsePoll(
        memberId: String,
        presetId: String,
        obj: JsonObject,
    ): WebBridgeOutcome {
        val tracker = trackers[memberId]
        if (tracker == null || tracker.presetId != presetId) {
            return WebBridgeOutcome.Failed(
                "the send baseline is missing (no dispatched send is being tracked " +
                    "for this member); refusing to import an existing reply",
            )
        }
        val href = obj.stringField("href")
        val userCount = obj.intField("userCount")
        val assistantCount = obj.intField("assistantCount")
        val matchedCount = obj.intField("matchedCount")
        val composerCleared = obj.boolField("composerCleared")
        val candidateAnchored = obj.boolField("candidateAnchored")
        val generating = obj.boolField("generating")
        if (href.isBlank() || userCount == null || userCount < 0 ||
            assistantCount == null || assistantCount < 0 ||
            matchedCount == null || matchedCount < 0 || matchedCount > userCount ||
            composerCleared == null || candidateAnchored == null || generating == null
        ) {
            clearTurn(memberId)
            return WebBridgeOutcome.Failed("the page bridge returned an unreadable poll result")
        }
        val decision =
            tracker.observe(
                WebPollObservation(
                    href = href,
                    composerCleared = composerCleared,
                    userCount = userCount,
                    assistantCount = assistantCount,
                    matchedCount = matchedCount,
                    candidateAnchored = candidateAnchored,
                    generating = generating,
                    candidateText = obj.stringField("text"),
                ),
                System.currentTimeMillis(),
            )
        return when (decision) {
            is WebTurnDecision.Pending -> WebBridgeOutcome.Pending(decision.partialText)
            is WebTurnDecision.Reply ->
                if (decision.text.isBlank()) {
                    WebBridgeOutcome.Failed("the service reply was empty; nothing was imported")
                } else {
                    WebBridgeOutcome.Reply(decision.text)
                }
            is WebTurnDecision.Failed -> {
                clearTurn(memberId)
                WebBridgeOutcome.Failed(decision.reason)
            }
        }
    }

    private fun clearTurn(memberId: String) {
        if (memberId.isEmpty()) return
        trackers.remove(memberId)
        pendingSends.remove(memberId)
    }

    private fun requireMemberId(memberId: String) {
        require(memberId.isNotBlank()) { "memberId must not be blank" }
    }

    private fun JsonObject.stringField(name: String): String =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull.orEmpty()

    private fun JsonObject.intField(name: String): Int? = (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

    private fun JsonObject.boolField(name: String): Boolean? = (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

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
        memberId: String,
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
                var o = {status: status, preset: ${jsString(preset.id)},
                  member: ${jsString(memberId)}};
                if (extra) { for (var k in extra) o[k] = extra[k]; }
                return JSON.stringify(o);
              }
              // Drop state an older bridge version may have left on window
              // (the packet, any captured stream text, and the old send
              // baseline). This bridge is DOM-only and keeps all turn
              // state in Kotlin: it never wraps fetch and never stores
              // the packet, a reply, or a baseline on window, where
              // navigation would destroy it anyway.
              delete window.__sodPacket;
              delete window.__sodStreamText;
              delete window.__sodStreamDone;
              delete window.__sodHooked;
              delete window.__sodBaseline;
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
              function blockText(el) { return el ? (el.innerText || el.textContent || '') : ''; }
              function normalizeText(s) { return (s || '').replace(/\s+/g, ' ').trim(); }
              // Every user block rendering this turn's unique marker, in
              // document order. The marker was verified absent before
              // the send, so a match can only be this turn's rendered
              // message — an earlier turn, or an older conversation the
              // owner opened while waiting, never contains it.
              function matchedUsers(marker) {
                var found = [];
                if (!marker) return found;
                var users = userBlocks();
                for (var i = 0; i < users.length; i++) {
                  var text = normalizeText(blockText(users[i]));
                  if (text.indexOf(marker) >= 0) found.push(users[i]);
                }
                return found;
              }
              // The assistant text answering our user block: the last
              // assistant block after it in document order with no other
              // user block in between. Anything else on a navigated page
              // belongs to another turn and is never offered.
              function anchoredAssistantText(userEl) {
                var users = userBlocks();
                var assistants = assistantBlocks();
                var best = '';
                for (var i = 0; i < assistants.length; i++) {
                  var a = assistants[i];
                  if (!(userEl.compareDocumentPosition(a) & 4)) continue;
                  var blocked = false;
                  for (var j = 0; j < users.length; j++) {
                    var u = users[j];
                    if (u === userEl) continue;
                    if ((userEl.compareDocumentPosition(u) & 4) &&
                        (u.compareDocumentPosition(a) & 4)) { blocked = true; break; }
                  }
                  if (!blocked) best = blockText(a);
                }
                return best.trim();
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
              function composerText(el) {
                if (!el) return '';
                if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') return el.value || '';
                return el.innerText || el.textContent || '';
              }
              // Evidence already visible in the click tick, if any. Empty
              // is not failure: the poll phase confirms asynchronously.
              // A URL change is not evidence and is not reported here,
              // and neither is a cleared composer: the owner or the page
              // can clear it without this packet being submitted.
              function sendEvidence(baseline, marker, matchedCountBefore) {
                if (needsLogin()) return '';
                // Our message specifically: a user block rendering this
                // turn's unique marker, which was absent before sending.
                if (matchedUsers(marker).length > matchedCountBefore) return 'user-message';
                if (assistantBlocks().length > baseline) return 'assistant-started';
                if (isGenerating()) return 'generating';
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
