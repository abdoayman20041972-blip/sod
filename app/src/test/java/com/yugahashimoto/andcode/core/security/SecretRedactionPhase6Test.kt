package com.yugahashimoto.andcode.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 6: known-secret layer, new shapes, high-entropy pass, log lines. All samples are fake. */
class SecretRedactionPhase6Test {
    @Test
    fun `known secret is scrubbed literally in any shape, including percent-encoded`() {
        val known = "plain-looking-value-123"
        val report =
            SecretRedaction.redactWithReport(
                "leaked $known and again $known via https://x.test/cb?k=plain-looking-value-123",
                knownSecrets = listOf(known),
            )
        assertFalse(report.text.contains(known))
        assertEquals(3, report.countsByKind[SecretRedaction.SecretKind.KNOWN_SECRET])
    }

    @Test
    fun `known secret with special chars is scrubbed percent-encoded too`() {
        val known = "p@ss w0rd!value"
        val redacted =
            SecretRedaction.redact(
                "raw $known encoded p%40ss%20w0rd%21value lower p%40ss%20w0rd%21value",
                knownSecrets = listOf(known),
            )
        assertFalse(redacted.contains(known))
        assertFalse(redacted.contains("p%40ss"))
    }

    @Test
    fun `short known values are not scrubbed`() {
        val redacted = SecretRedaction.redact("the pin is 1234 today", knownSecrets = listOf("1234"))
        assertEquals("the pin is 1234 today", redacted)
    }

    @Test
    fun `credential headers are scrubbed`() {
        val redacted =
            SecretRedaction.redact(
                "x-api-key: abcdef1234567890\nPrivate-Token: glpat-fakefakefakefake12\n" +
                    "Proxy-Authorization: Basic dXNlcjpzZWNyZXQ=",
            )
        assertFalse(redacted.contains("abcdef1234567890"))
        assertFalse(redacted.contains("dXNlcjpzZWNyZXQ="))
    }

    @Test
    fun `provider token shapes are scrubbed`() {
        val samples =
            listOf(
                "hf_ABCDEFGHIJKLMNOPQRSTUV",
                "gsk_ABCDEFGHIJKLMNOPQRSTUV",
                "xai-ABCDEFGHIJKLMNOPQRSTUV",
                "pplx-ABCDEFGHIJKLMNOPQRSTUV",
                "npm_ABCDEFGHIJKLMNOPQRSTUV",
                "dop_v1_0123456789abcdef0123456789abcdef",
                "sk_live_ABCDEFGHIJKLMNOP",
                "whsec_ABCDEFGHIJKLMNOP",
                "SG.ABCDEFGHIJKLMNOP.ABCDEFGHIJKLMNOPQRSTUV",
                "AGE-SECRET-KEY-1ABCDEFGHIJKLMNOPQRSTUVWXYZ",
            )
        for (sample in samples) {
            val redacted = SecretRedaction.redact("key $sample end")
            assertFalse("not scrubbed: $sample -> $redacted", redacted.contains(sample))
        }
    }

    @Test
    fun `webhook urls are scrubbed in the path`() {
        // Assembled so secret scanning does not flag the fake samples as real webhooks.
        val discord =
            SecretRedaction.redact(
                "hook https://discord" + ".com/api/webhooks/123456789/abcdef-XYZ_123 done",
            )
        assertFalse(discord.contains("abcdef-XYZ_123"))
        val slack =
            SecretRedaction.redact(
                "hook https://hooks" + ".slack.com/services/T00000000/B00000000/abcdefghijklmnopqrstuvwx done",
            )
        assertFalse(slack.contains("abcdefghijklmnopqrstuvwx"))
    }

    @Test
    fun `cli flags are scrubbed but similar flags stay readable`() {
        val redacted = SecretRedaction.redact("run --api-key abcdef123456 --token=xyz789secret --token-count 5 --passwordless")
        assertFalse(redacted.contains("abcdef123456"))
        assertFalse(redacted.contains("xyz789secret"))
        assertTrue(redacted.contains("--token-count 5"))
        assertTrue(redacted.contains("--passwordless"))
    }

    @Test
    fun `quoted multi-word assignments are scrubbed whole`() {
        val redacted = SecretRedaction.redact("""password="two words secret" and {"api_key": "abc def ghi"}""")
        assertFalse(redacted.contains("two words"))
        assertFalse(redacted.contains("abc def"))
    }

    @Test
    fun `connection strings for any scheme are scrubbed`() {
        val redacted =
            SecretRedaction.redact(
                "postgres://alice:hunter2pass@db.example.com:5432/app redis://:onlypass@cache:6379 " +
                    "amqp://bob:rabbitpass@mq/vhost",
            )
        assertFalse(redacted.contains("hunter2pass"))
        assertFalse(redacted.contains("onlypass"))
        assertFalse(redacted.contains("rabbitpass"))
        assertTrue(redacted.contains("db.example.com"))
    }

    @Test
    fun `oauth fragment is scrubbed but plain anchors stay`() {
        val redacted =
            SecretRedaction.redact(
                "cb https://app.example.com/callback#access_token=abc123&state=xyz " +
                    "doc https://example.com/guide#installation",
            )
        assertFalse(redacted.contains("access_token=abc123"))
        assertTrue(redacted.contains("#installation"))
    }

    @Test
    fun `labelled seed phrase is scrubbed, unlabelled word list is not`() {
        val phrase = "legal winner thank year wave sausage worth useful legal winner thank yellow"
        val redacted = SecretRedaction.redact("seed phrase: $phrase")
        assertFalse(redacted.contains("sausage"))
        val plain = SecretRedaction.redact("words: $phrase")
        assertTrue(plain.contains("sausage"))
    }

    @Test
    fun `pgp private key block is scrubbed whole`() {
        val block =
            "-----BEGIN PGP PRIVATE KEY BLOCK-----\nabc123\ndef456\n-----END PGP PRIVATE KEY BLOCK-----"
        val redacted = SecretRedaction.redact("key:\n$block\ndone")
        assertFalse(redacted.contains("abc123"))
        assertTrue(redacted.contains("done"))
    }

    @Test
    fun `high entropy opaque token is scrubbed`() {
        val token = "aB3dF6hJkL9mNpQrStUvWxYz0123456789AbCdEfGhIjKlMnOpQrStUv"
        val report = SecretRedaction.redactWithReport("value $token end")
        assertFalse(report.text.contains(token))
        assertEquals(1, report.countsByKind[SecretRedaction.SecretKind.HIGH_ENTROPY])
    }

    @Test
    fun `git shas uuids identifiers and arabic text survive`() {
        val text =
            "commit 5ba99b4ee321d134001d2e21994dd069b3eab15c id " +
                "123e4567-e89b-12d3-a456-426614174000 fn " +
                "buildHandoffContextForTheNextAgentSessionWithoutSecrets " +
                "السلام عليكم ورحمة الله وبركاته هذا نص عربي عادي تماما"
        assertEquals(text, SecretRedaction.redact(text))
    }

    @Test
    fun `redaction is idempotent with the new shapes`() {
        val input =
            "x-api-key: abcdef123456 --token=xyz789secret " +
                "postgres://alice:hunter2pass@db/app hf_ABCDEFGHIJKLMNOPQRSTUV " +
                "aB3dF6hJkL9mNpQrStUvWxYz0123456789AbCdEfGhIjKlMnOpQrStUv"
        val once = SecretRedaction.redactWithReport(input)
        val twice = SecretRedaction.redactWithReport(once.text)
        assertTrue(once.hasSecrets)
        assertEquals(once.text, twice.text)
        assertFalse(twice.hasSecrets)
    }

    @Test
    fun `log message redacts dynamic text and throwable message, bounded`() {
        val error = IllegalStateException("provider echoed hf_ABCDEFGHIJKLMNOPQRSTUV back")
        val line = SecretRedaction.logMessage("failed with password=hunter2pass", error)
        assertFalse(line.contains("hunter2pass"))
        assertFalse(line.contains("hf_ABCDEFGHIJKLMNOPQRSTUV"))
        assertTrue(line.contains("IllegalStateException"))
        assertTrue(SecretRedaction.logMessage("x".repeat(5_000)).length <= 1_000)
    }
}
