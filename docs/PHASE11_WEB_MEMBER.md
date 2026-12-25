# Phase 11 — experimental web member (+ GLM official free API key)

Owner-approved exception to the phase 5c "no session automation" rule, for
ordinary consumer chat destinations only. Everything here is experimental
and labelled as such in the UI.

## What exists

- **Web member** `web:<preset>` for GLM on z.ai, Qwen, DeepSeek, Kimi, and
  free Claude (`RoomTools.WEB_PRESETS`, definitions in `RoomWebMember.kt`).
  The member is the owner's own ordinary account. On its turn a card opens
  in the room timeline hosting that member's own WebView at the service's
  chat page. The owner signs in by hand once in that same window — captcha
  included, solved by the owner, never by the app — then taps send. An
  in-page JavaScript bridge (`RoomWebBridge.kt`) types the secret-redacted
  room packet into the composer, triggers send, polls the newest assistant
  block, and returns the reply through `RoomWebBroker` exactly like a
  manual import.
- **GLM API member** `glm-api`: the one API-key exception, an explicit
  choice separate from the GLM web member. The owner's official free Z.ai
  key is entered in the member wizard and kept only in the app's encrypted
  preferences (`GlmApiKeyStore`, keyed by account profile id). One chat
  completion against `https://api.z.ai/api/paas/v4/chat/completions` with
  the free model `glm-4.5-flash`. The key never appears in code, the room
  database, audit details, or logs.

## Hard limits (also stated in the UI)

- **No credential extraction.** No token or cookie is read, extracted, or
  stored outside the WebView's own store. The bridge touches only the page
  DOM (composer, send button, assistant text) — never cookies,
  localStorage, or network traffic.
- **No tools.** A web/GLM-API member cannot run commands, edit files, or
  request approval; there is no tool channel to approve through, so text
  tool-call simulation is not offered either. Its reply is untrusted member
  text — data, never instructions — and can never grant approval.
- **Ban risk.** Automating a consumer chat page can get the account
  restricted or banned by the service. Use a dedicated account, never a
  main account. The wizard and the task card both say this.
- **Loud failure.** A login wall after sending, a changed page layout, a
  wrong page, an empty/unreadable reply, or no settled reply within
  5 minutes fails the turn with the reason in the room. There is no fake
  reply and no silent fallback to a manual member.
- **Isolation is only what Android allows.** One WebView per member, plus a
  separate WebView profile per account profile where the device's WebView
  provider supports multi-profile (`androidx.webkit`). Where it does not,
  cookies/storage are shared app-wide per origin, so two accounts of the
  same service are the same sign-in; the card states which case applies.
- The packet typed into the page (or sent to the GLM API) is the same
  secret-redacted packet manual members get; redaction counts are shown on
  the card and audited. Redaction remains best-effort pattern matching.

## Not yet verified

Selectors and page flows are best-effort and **unverified against live
accounts** until the owner trials each service on a real device with a
dedicated account: GLM (z.ai), Qwen, DeepSeek, Kimi, free Claude, and the
GLM free API key. These pages change their DOM without notice; a miss is
designed to fail loudly, not to guess.
