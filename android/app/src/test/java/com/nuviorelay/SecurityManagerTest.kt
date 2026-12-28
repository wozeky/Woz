package com.nuviorelay

import com.nuviorelay.core.InMemorySecretStorage
import com.nuviorelay.core.PairRequestStatus
import com.nuviorelay.core.PinVerificationResult
import com.nuviorelay.core.SecurityManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityManagerTest {

    @Test
    fun deviceIdIsStableAcrossInstances() {
        val storage = InMemorySecretStorage()
        val s1 = SecurityManager(storage)
        val s2 = SecurityManager(storage)
        assertEquals(s1.deviceId, s2.deviceId)
        assertTrue(s1.deviceId.length >= 32)
    }

    @Test
    fun pinPairingSucceedsAndIsSingleUse() {
        var now = 1_000_000L
        val mgr = SecurityManager(InMemorySecretStorage(), clockMs = { now })
        val pin = mgr.generatePin()
        assertEquals(6, pin.length)
        assertTrue(pin.all { it.isDigit() })

        val ok = mgr.verifyPinAndPair(pin, "tv-1", "Living Room TV")
        assertTrue(ok is PinVerificationResult.Success)
        val device = (ok as PinVerificationResult.Success).device
        assertNotNull(mgr.validateAuthToken(device.token))

        // Second use of same PIN must fail
        val second = mgr.verifyPinAndPair(pin, "tv-2", "Bedroom TV")
        assertTrue(second is PinVerificationResult.ExpiredOrMissing)
    }

    @Test
    fun pinLockoutAfterFiveFailedAttempts() {
        var now = 1_000_000L
        val mgr = SecurityManager(InMemorySecretStorage(), clockMs = { now })
        val pin = mgr.generatePin()
        val wrongPin = if (pin == "000000") "111111" else "000000"

        repeat(4) { i ->
            val res = mgr.verifyPinAndPair(wrongPin, "tv-1", "TV")
            assertTrue(res is PinVerificationResult.InvalidPin)
            assertEquals(4 - i, (res as PinVerificationResult.InvalidPin).remainingAttempts)
        }

        val fifth = mgr.verifyPinAndPair(wrongPin, "tv-1", "TV")
        assertTrue(fifth is PinVerificationResult.LockedOut)

        // Even correct PIN is rejected while locked out
        val whileLocked = mgr.verifyPinAndPair(pin, "tv-1", "TV")
        assertTrue(whileLocked is PinVerificationResult.LockedOut)

        // After 60 seconds lockout clears
        now += 61_000L
        val afterLock = mgr.verifyPinAndPair(wrongPin, "tv-1", "TV")
        assertTrue(afterLock is PinVerificationResult.ExpiredOrMissing)
    }

    @Test
    fun pinExpiresAfterFiveMinutes() {
        var now = 1_000_000L
        val mgr = SecurityManager(InMemorySecretStorage(), clockMs = { now })
        val pin = mgr.generatePin()
        now += SecurityManager.PIN_TTL_MS + 1_000L
        val res = mgr.verifyPinAndPair(pin, "tv-1", "TV")
        assertTrue(res is PinVerificationResult.ExpiredOrMissing)
    }

    @Test
    fun pendingPairRequestIssuesTokenOnce() {
        var now = 2_000_000L
        val mgr = SecurityManager(InMemorySecretStorage(), clockMs = { now })
        val req = mgr.createPendingPairRequest("tv-abc", "Samsung QLED", "192.168.1.50")

        assertEquals(PairRequestStatus.PENDING, mgr.pollPendingRequest(req.requestId).status)
        assertEquals(1, mgr.pendingRequests.value.size)

        val paired = mgr.approvePendingRequest(req.requestId)
        assertNotNull(paired)
        assertEquals(0, mgr.pendingRequests.value.size)

        val firstPoll = mgr.pollPendingRequest(req.requestId)
        assertEquals(PairRequestStatus.APPROVED, firstPoll.status)
        assertEquals(paired!!.token, firstPoll.token)

        val secondPoll = mgr.pollPendingRequest(req.requestId)
        assertEquals(PairRequestStatus.APPROVED, secondPoll.status)
        assertNull(secondPoll.token)
    }

    @Test
    fun pendingPairRequestRejectFlow() {
        val mgr = SecurityManager(InMemorySecretStorage())
        val req = mgr.createPendingPairRequest("tv-rej", "Guest TV", "192.168.1.77")
        assertTrue(mgr.rejectPendingRequest(req.requestId))
        val poll = mgr.pollPendingRequest(req.requestId)
        assertEquals(PairRequestStatus.REJECTED, poll.status)
        assertNull(poll.token)
    }

    @Test
    fun streamTokenRegistryValidatesRenewsAndInvalidates() {
        var now = 10_000L
        val mgr = SecurityManager(InMemorySecretStorage(), clockMs = { now })
        val entry = mgr.streamTokens.mint("ABCDEF1234", 2, "tv-1")

        // Mismatch hash/idx rejected
        assertNull(mgr.streamTokens.validateAndTouch(entry.token, "wrong", 2))
        assertNull(mgr.streamTokens.validateAndTouch(entry.token, "abcdef1234", 1))

        // Activity renews TTL
        now += 3L * 60L * 60L * 1000L
        assertNotNull(mgr.streamTokens.validateAndTouch(entry.token, "abcdef1234", 2))
        now += 3L * 60L * 60L * 1000L
        assertNotNull(mgr.streamTokens.validateAndTouch(entry.token, "abcdef1234", 2))

        // Drop invalidates token
        val removed = mgr.streamTokens.invalidateByHash("ABCDEF1234")
        assertEquals(1, removed)
        assertNull(mgr.streamTokens.validateAndTouch(entry.token, "abcdef1234", 2))

        // Expiry check
        val e2 = mgr.streamTokens.mint("999999", 1, "tv-1")
        now += 4L * 60L * 60L * 1000L + 10L
        assertNull(mgr.streamTokens.validateAndTouch(e2.token, "999999", 1))
    }

    @Test
    fun privateLanIpv4ValidationIsStrict() {
        assertTrue(SecurityManager.isPrivateLanIpv4("127.0.0.1"))
        assertTrue(SecurityManager.isPrivateLanIpv4("10.0.0.5"))
        assertTrue(SecurityManager.isPrivateLanIpv4("172.16.0.1"))
        assertTrue(SecurityManager.isPrivateLanIpv4("172.31.255.254"))
        assertTrue(SecurityManager.isPrivateLanIpv4("192.168.1.42"))
        assertTrue(SecurityManager.isPrivateLanIpv4("::ffff:192.168.0.10"))
        assertTrue(SecurityManager.isPrivateLanIpv4("::1"))

        assertFalse(SecurityManager.isPrivateLanIpv4("8.8.8.8"))
        assertFalse(SecurityManager.isPrivateLanIpv4("1.1.1.1"))
        assertFalse(SecurityManager.isPrivateLanIpv4("172.15.255.255"))
        assertFalse(SecurityManager.isPrivateLanIpv4("172.32.0.1"))
        assertFalse(SecurityManager.isPrivateLanIpv4("192.169.1.1"))
        assertFalse(SecurityManager.isPrivateLanIpv4("100.64.0.1"))
        assertFalse(SecurityManager.isPrivateLanIpv4("203.0.113.1"))
        assertFalse(SecurityManager.isPrivateLanIpv4("not-an-ip"))
    }

    @Test
    fun redactSecretsMasksHeadersJsonAndStreamPaths() {
        val raw = """
            REQ X-Nuvio-Token: abc123SECRET
            HDR Authorization: Bearer topsecret
            BODY {"token":"tok999","pin":"123456","streamToken":"st777"}
            URL GET /stream/myStreamTokenXYZ/deadbeef/1/movie.mkv HTTP/1.1
        """.trimIndent()
        val redacted = SecurityManager.redactSecrets(raw)

        assertFalse(redacted.contains("abc123SECRET"))
        assertFalse(redacted.contains("topsecret"))
        assertFalse(redacted.contains("tok999"))
        assertFalse(redacted.contains("123456"))
        assertFalse(redacted.contains("st777"))
        assertFalse(redacted.contains("myStreamTokenXYZ"))
        assertTrue(redacted.contains("/stream/[REDACTED]/deadbeef/1/movie.mkv"))
        assertNotEquals(raw, redacted)
    }

    @Test
    fun pairedDevicesDoNotPersistPlaintextTokenAtRest() {
        val storage = InMemorySecretStorage()
        val mgr = SecurityManager(storage)
        val pin = mgr.generatePin()
        val res = mgr.verifyPinAndPair(pin, "tv-secure", "OLED") as PinVerificationResult.Success
        val token = res.device.token
        val rawStored = storage.getString("relay_paired_devices").orEmpty()
        assertFalse(rawStored.contains(token))
        assertTrue(rawStored.contains(res.device.tokenHash))

        val reloaded = SecurityManager(storage)
        assertNotNull(reloaded.validateAuthToken(token))
    }

    @Test
    fun streamTokensSupportSessionScopedInvalidation() {
        val mgr = SecurityManager(InMemorySecretStorage())
        val t1 = mgr.streamTokens.mint("hash1234", 1, "tv-1", sessionId = "s1")
        val t2 = mgr.streamTokens.mint("hash1234", 1, "tv-2", sessionId = "s2")

        assertTrue(mgr.streamTokens.hasActiveTokensForHash("hash1234", excludingTvId = "tv-1"))
        val removed1 = mgr.streamTokens.invalidateBySession("tv-1", "hash1234", "s1")
        assertEquals(1, removed1)
        assertNull(mgr.streamTokens.validateAndTouch(t1.token, "hash1234", 1))
        assertNotNull(mgr.streamTokens.validateAndTouch(t2.token, "hash1234", 1))
        assertTrue(mgr.streamTokens.hasActiveTokensForHash("hash1234"))

        val removed2 = mgr.streamTokens.invalidateBySession("tv-2", "hash1234", "s2")
        assertEquals(1, removed2)
        assertFalse(mgr.streamTokens.hasActiveTokensForHash("hash1234"))
    }

    @Test
    fun createPendingPairRequestRateLimitsPerIp() {
        var now = 10_000L
        val mgr = SecurityManager(InMemorySecretStorage(), clockMs = { now })
        repeat(5) { idx ->
            mgr.createPendingPairRequest("tv-rl-$idx", "TV $idx", "192.168.1.99")
        }
        var threw = false
        try {
            mgr.createPendingPairRequest("tv-rl-6", "TV 6", "192.168.1.99")
        } catch (_: com.nuviorelay.core.PairRateLimitException) {
            threw = true
        }
        assertTrue(threw)

        now += 61_000L
        val afterWindow = mgr.createPendingPairRequest("tv-rl-after", "TV After", "192.168.1.99")
        assertNotNull(afterWindow.requestId)
    }

    @Test
    fun redactSecretsMasksTrackerPasskeysAndMagnets() {
        val raw = "https://private.tracker/announce/0123456789abcdef0123456789abcdef?passkey=myPassKey99&key=k123&tr=udp%3A%2F%2Ftracker.example.org%3A1337"
        val redacted = SecurityManager.redactSecrets(raw)
        assertFalse(redacted.contains("0123456789abcdef0123456789abcdef"))
        assertFalse(redacted.contains("myPassKey99"))
        assertFalse(redacted.contains("k123"))
        assertFalse(redacted.contains("tracker.example.org"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun turkishLocaleWireNamesAndHashesStayAscii() {
        val prev = java.util.Locale.getDefault()
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr"))
        try {
            assertEquals("pending", PairRequestStatus.PENDING.wireName())
            assertEquals("approved", PairRequestStatus.APPROVED.wireName())
            assertEquals("rejected", PairRequestStatus.REJECTED.wireName())
            assertEquals("expired", PairRequestStatus.EXPIRED.wireName())

            val mgr = SecurityManager(InMemorySecretStorage())
            val entry = mgr.streamTokens.mint("ABCDEF1234I", 1, "tv-tr", sessionId = "s-tr")
            assertEquals("abcdef1234i", entry.infoHash)
            assertNotNull(mgr.streamTokens.validateAndTouch(entry.token, "abcdef1234i", 1))
        } finally {
            java.util.Locale.setDefault(prev)
        }
    }
}
