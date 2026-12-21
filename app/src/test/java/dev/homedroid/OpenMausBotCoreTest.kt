package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenMausBotCoreTest {

    @Test
    fun parseSessionsHandlesValidAndMalformed() {
        assertEquals(0, OpenMausBotCore.parseSessions("""{"sessions":[]}"""))
        assertEquals(2, OpenMausBotCore.parseSessions("""{"sessions":[{"id":"a"},{"id":"b"}]}"""))
        assertNull(OpenMausBotCore.parseSessions("""{"sessions":null}"""))
        assertNull(OpenMausBotCore.parseSessions("""{"sessions":"nope"}"""))
        assertNull(OpenMausBotCore.parseSessions("""{}"""))
        assertNull(OpenMausBotCore.parseSessions("not-json"))
    }

    @Test
    fun parsePublicUrlHandlesValidAndMissing() {
        assertEquals("https://bot.ts.net:8799", OpenMausBotCore.parsePublicUrl("""{"pairings":[],"publicUrl":"https://bot.ts.net:8799"}"""))
        assertNull(OpenMausBotCore.parsePublicUrl("""{"pairings":[],"publicUrl":null}"""))
        assertNull(OpenMausBotCore.parsePublicUrl("""{"pairings":[],"publicUrl":"   "}"""))
        assertNull(OpenMausBotCore.parsePublicUrl("""{"pairings":[]}"""))
        assertNull(OpenMausBotCore.parsePublicUrl("bad"))
    }

    @Test
    fun parsePairingValidatesFieldsAndBuildsFallbackUrl() {
        val explicit = OpenMausBotCore.parsePairing(
            """{"id":"p1","code":"ABCD-1234","expiresAt":1900000000000,"url":"https://bot.example/pair#code=ABCD-1234"}""",
            tailscaleDns = "phone.tail.ts.net.",
        )!!
        assertEquals("p1", explicit.id)
        assertEquals("ABCD-1234", explicit.code)
        assertEquals(1900000000000L, explicit.expiresAt)
        assertEquals("https://bot.example/pair#code=ABCD-1234", explicit.url)

        val fallback = OpenMausBotCore.parsePairing(
            """{"id":"p2","code":" WXYZ-5678 ","expiresAt":1900000000000,"url":null}""",
            tailscaleDns = "phone.tail.ts.net.",
        )!!
        assertEquals("WXYZ-5678", fallback.code)
        assertEquals("https://phone.tail.ts.net:8799/pair#code=WXYZ-5678", fallback.url)

        val noUrlNoDns = OpenMausBotCore.parsePairing(
            """{"id":"p3","code":"EFGH-9999","expiresAt":1900000000000}""",
            tailscaleDns = null,
        )!!
        assertNull(noUrlNoDns.url)

        assertNull(OpenMausBotCore.parsePairing("""{"id":"p4","code":"   ","expiresAt":1900000000000}"""))
        assertNull(OpenMausBotCore.parsePairing("""{"id":"p5","code":"ABCD-1234","expiresAt":0}"""))
        assertNull(OpenMausBotCore.parsePairing("""{"id":"p6","code":"ABCD-1234","expiresAt":-5}"""))
        assertNull(OpenMausBotCore.parsePairing("""{"id":"p7","code":null,"expiresAt":1900000000000}"""))
        assertNull(OpenMausBotCore.parsePairing("not-json"))
    }

    @Test
    fun fallbackPairingUrlStripsTrailingDotAndRejectsBlank() {
        assertEquals(
            "https://my-phone.ts.net:8799/pair#code=1234-5678",
            OpenMausBotCore.fallbackPairingUrl("1234-5678", "my-phone.ts.net."),
        )
        assertNull(OpenMausBotCore.fallbackPairingUrl("1234-5678", ""))
        assertNull(OpenMausBotCore.fallbackPairingUrl("1234-5678", "   "))
        assertNull(OpenMausBotCore.fallbackPairingUrl("1234-5678", null))
        assertNull(OpenMausBotCore.fallbackPairingUrl("  ", "my-phone.ts.net"))
    }

    @Test
    fun statusExpiryAndToJson() {
        val now = 1_000_000L
        val active = OpenMausBotCore.Status(
            pairedCount = 0,
            code = "ABCD-1234",
            url = "https://phone.ts.net:8799/pair#code=ABCD-1234",
            expiresAt = now + 120_500L,
            publicUrl = "https://phone.ts.net:8799",
        )
        assertTrue(active.hasActiveCode(now))
        assertTrue(active.needsFirstPair())
        val jActive = active.toJson(now)
        assertEquals(0, jActive.getInt("pairedCount"))
        assertTrue(jActive.getBoolean("needsPair"))
        assertEquals("ABCD-1234", jActive.getString("code"))
        assertEquals("https://phone.ts.net:8799/pair#code=ABCD-1234", jActive.getString("url"))
        assertEquals(now + 120_500L, jActive.getLong("expiresAt"))
        assertEquals(120L, jActive.getLong("remainingSec"))
        assertEquals("https://phone.ts.net:8799", jActive.getString("publicUrl"))

        // Exact expiry boundary omits code fields.
        assertFalse(active.hasActiveCode(now + 120_500L))
        val jExpired = active.toJson(now + 120_500L)
        assertFalse(jExpired.has("code"))
        assertFalse(jExpired.has("url"))
        assertFalse(jExpired.has("expiresAt"))
        assertFalse(jExpired.has("remainingSec"))
        assertTrue(jExpired.getBoolean("needsPair"))

        val paired = OpenMausBotCore.Status(pairedCount = 2, error = "timeout")
        assertFalse(paired.needsFirstPair())
        val jPaired = paired.toJson(now)
        assertEquals(2, jPaired.getInt("pairedCount"))
        assertFalse(jPaired.getBoolean("needsPair"))
        assertEquals("timeout", jPaired.getString("error"))
    }
}
