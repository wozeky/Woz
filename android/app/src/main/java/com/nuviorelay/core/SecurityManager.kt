package com.nuviorelay.core

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface SecretStorage {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

class InMemorySecretStorage : SecretStorage {
    private val map = ConcurrentHashMap<String, String>()
    override fun getString(key: String): String? = map[key]
    override fun putString(key: String, value: String) {
        map[key] = value
    }
    override fun remove(key: String) {
        map.remove(key)
    }
}

/**
 * Encrypts preference values using an AES-256-GCM key stored in AndroidKeyStore.
 * Avoids the deprecated androidx.security:security-crypto artifact.
 */
class EncryptedPrefsSecretStorage(context: Context) : SecretStorage {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val keyLock = Any()

    override fun getString(key: String): String? {
        val raw = prefs.getString(key, null) ?: return null
        return try {
            val parts = raw.split(":", limit = 2)
            if (parts.size != 2) return null
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val cipherBytes = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    override fun putString(key: String, value: String) {
        try {
            encryptAndSave(key, value)
        } catch (_: Exception) {
            try {
                resetKey()
                encryptAndSave(key, value)
            } catch (_: Exception) {
                // Never crash the app on transient or corrupted AndroidKeyStore failures
            }
        }
    }

    private fun encryptAndSave(key: String, value: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val encrypted = Base64.encodeToString(
            cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8)),
            Base64.NO_WRAP
        )
        prefs.edit().putString(key, "$iv:$encrypted").apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    private fun resetKey() = synchronized(keyLock) {
        try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS)
            }
        } catch (_: Exception) {
        }
    }

    private fun getOrCreateKey(): SecretKey = synchronized(keyLock) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        private const val PREFS_NAME = "nuvio_relay_secrets"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "nuvio_relay_master_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

data class PairedTvDevice(
    val tvId: String,
    val tvName: String,
    val tokenHash: String,
    val token: String,
    val pairedAtMs: Long,
    val lastSeenAtMs: Long
) {
    fun fingerprint(): String = tokenHash.take(12)
}

enum class PairRequestStatus {
    PENDING,
    APPROVED,
    REJECTED,
    EXPIRED;

    fun wireName(): String = name.lowercase(Locale.US)
}

data class PendingPairRequest(
    val requestId: String,
    val tvId: String,
    val tvName: String,
    val remoteIp: String,
    val createdAtMs: Long,
    val status: PairRequestStatus = PairRequestStatus.PENDING,
    val issuedToken: String? = null
)

data class ActivePinState(
    val pin: String? = null,
    val expiresAtMs: Long = 0L,
    val failedAttempts: Int = 0,
    val lockedUntilMs: Long = 0L
)

data class StreamTokenEntry(
    val token: String,
    val infoHash: String,
    val fileIdx: Int,
    val tvId: String,
    val sessionId: String = "",
    val createdAtMs: Long,
    @Volatile var lastActivityMs: Long
)

class StreamTokenRegistry(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val random: SecureRandom = SecureRandom()
) {
    private val entries = ConcurrentHashMap<String, StreamTokenEntry>()

    fun mint(
        infoHash: String,
        fileIdx: Int,
        tvId: String,
        sessionId: String = ""
    ): StreamTokenEntry {
        pruneExpired()
        val normalizedHash = infoHash.lowercase(Locale.US).trim()
        val token = SecurityManager.generateUrlSafeToken(32, random)
        val now = clockMs()
        val entry = StreamTokenEntry(
            token = token,
            infoHash = normalizedHash,
            fileIdx = fileIdx,
            tvId = tvId,
            sessionId = sessionId.trim().take(64),
            createdAtMs = now,
            lastActivityMs = now
        )
        entries[token] = entry
        return entry
    }

    fun validateAndTouch(token: String, infoHash: String? = null, fileIdx: Int? = null): StreamTokenEntry? {
        if (token.isBlank()) return null
        val entry = entries[token] ?: return null
        val now = clockMs()
        if (now - entry.lastActivityMs > ttlMs) {
            entries.remove(token)
            return null
        }
        if (infoHash != null && !entry.infoHash.equals(infoHash.trim(), ignoreCase = true)) {
            return null
        }
        if (fileIdx != null && entry.fileIdx != fileIdx) {
            return null
        }
        entry.lastActivityMs = now
        return entry
    }

    fun invalidateByHash(infoHash: String): Int {
        val normalized = infoHash.lowercase(Locale.US).trim()
        var removed = 0
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            val item = iter.next()
            if (item.value.infoHash == normalized) {
                iter.remove()
                removed++
            }
        }
        return removed
    }

    fun invalidateBySession(tvId: String, infoHash: String, sessionId: String? = null): Int {
        val normalized = infoHash.lowercase(Locale.US).trim()
        val safeSession = sessionId?.trim().orEmpty()
        var removed = 0
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next().value
            val hashMatches = e.infoHash == normalized
            val tvMatches = e.tvId == tvId
            val sessionMatches = safeSession.isEmpty() || e.sessionId == safeSession
            if (hashMatches && tvMatches && sessionMatches) {
                iter.remove()
                removed++
            }
        }
        return removed
    }

    fun invalidateByTvAndHash(tvId: String, infoHash: String, excludingSessionId: String? = null): Int {
        val normalized = infoHash.lowercase(Locale.US).trim()
        val keepSession = excludingSessionId?.trim().orEmpty()
        var removed = 0
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next().value
            val matches = e.tvId == tvId && e.infoHash == normalized
            val excluded = keepSession.isNotEmpty() && e.sessionId == keepSession
            if (matches && !excluded) {
                iter.remove()
                removed++
            }
        }
        return removed
    }

    fun activeSessionCountForHash(infoHash: String): Int {
        pruneExpired()
        val normalized = infoHash.lowercase(Locale.US).trim()
        val distinct = HashSet<String>()
        for (entry in entries.values) {
            if (entry.infoHash == normalized) {
                val sid = entry.sessionId.ifEmpty { entry.token }
                distinct.add("${entry.tvId}:$sid")
            }
        }
        return distinct.size
    }

    fun hasActiveTokensForHash(infoHash: String, excludingTvId: String? = null): Boolean {
        pruneExpired()
        val normalized = infoHash.lowercase(Locale.US).trim()
        return entries.values.any { entry ->
            entry.infoHash == normalized && (excludingTvId == null || entry.tvId != excludingTvId)
        }
    }

    fun invalidateByTvId(tvId: String): Int {
        var removed = 0
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            val item = iter.next()
            if (item.value.tvId == tvId) {
                iter.remove()
                removed++
            }
        }
        return removed
    }

    fun activeCount(): Int {
        pruneExpired()
        return entries.size
    }

    fun clear() {
        entries.clear()
    }

    private fun pruneExpired() {
        val now = clockMs()
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next().value
            if (now - entry.lastActivityMs > ttlMs) {
                iter.remove()
            }
        }
    }

    companion object {
        const val DEFAULT_TTL_MS: Long = 4L * 60L * 60L * 1000L
    }
}

sealed class PinVerificationResult {
    data class Success(val device: PairedTvDevice) : PinVerificationResult()
    data class InvalidPin(val remainingAttempts: Int) : PinVerificationResult()
    data class LockedOut(val retryAfterSec: Long) : PinVerificationResult()
    data object ExpiredOrMissing : PinVerificationResult()
}

data class PairStatusResult(
    val status: PairRequestStatus,
    val token: String? = null
)

class SecurityManager(
    private val storage: SecretStorage,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val random: SecureRandom = SecureRandom()
) {
    private val lock = Any()
    val streamTokens = StreamTokenRegistry(clockMs = clockMs, random = random)

    val deviceId: String = loadOrCreateDeviceId()

    private val _pairedDevices = MutableStateFlow(loadPairedDevices())
    val pairedDevices: StateFlow<List<PairedTvDevice>> = _pairedDevices.asStateFlow()

    private val _pinState = MutableStateFlow(ActivePinState())
    val pinState: StateFlow<ActivePinState> = _pinState.asStateFlow()

    private val _pendingRequests = MutableStateFlow<List<PendingPairRequest>>(emptyList())
    val pendingRequests: StateFlow<List<PendingPairRequest>> = _pendingRequests.asStateFlow()

    private val allRequests = LinkedHashMap<String, PendingPairRequest>()
    private val pairAttemptsByIp = ConcurrentHashMap<String, ArrayDeque<Long>>()

    fun generatePin(): String = synchronized(lock) {
        val now = clockMs()
        val num = random.nextInt(1_000_000)
        val pin = String.format(Locale.US, "%06d", num)
        val lockedUntil = if (_pinState.value.lockedUntilMs > now) _pinState.value.lockedUntilMs else 0L
        _pinState.value = ActivePinState(
            pin = pin,
            expiresAtMs = now + PIN_TTL_MS,
            failedAttempts = if (lockedUntil > 0L) _pinState.value.failedAttempts else 0,
            lockedUntilMs = lockedUntil
        )
        pin
    }

    fun clearPin() = synchronized(lock) {
        _pinState.value = ActivePinState()
    }

    fun verifyPinAndPair(pin: String, tvId: String, tvName: String): PinVerificationResult = synchronized(lock) {
        val now = clockMs()
        val current = _pinState.value
        if (current.lockedUntilMs > now) {
            val retrySec = ((current.lockedUntilMs - now) + 999L) / 1000L
            return PinVerificationResult.LockedOut(retrySec)
        }
        val expected = current.pin
        if (expected == null || now > current.expiresAtMs) {
            _pinState.value = ActivePinState()
            return PinVerificationResult.ExpiredOrMissing
        }
        val trimmedPin = pin.trim()
        val matches = MessageDigest.isEqual(
            expected.toByteArray(StandardCharsets.UTF_8),
            trimmedPin.toByteArray(StandardCharsets.UTF_8)
        )
        if (!matches) {
            val attempts = current.failedAttempts + 1
            return if (attempts >= MAX_PIN_ATTEMPTS) {
                _pinState.value = ActivePinState(
                    pin = null,
                    expiresAtMs = 0L,
                    failedAttempts = attempts,
                    lockedUntilMs = now + PIN_LOCKOUT_MS
                )
                PinVerificationResult.LockedOut(PIN_LOCKOUT_MS / 1000L)
            } else {
                _pinState.value = current.copy(failedAttempts = attempts)
                PinVerificationResult.InvalidPin(MAX_PIN_ATTEMPTS - attempts)
            }
        }
        // Valid PIN: clear single-use PIN and issue device token
        _pinState.value = ActivePinState()
        val device = upsertPairedDevice(tvId, tvName)
        return PinVerificationResult.Success(device)
    }

    fun createPendingPairRequest(tvId: String, tvName: String, remoteIp: String): PendingPairRequest = synchronized(lock) {
        pruneRequestsLocked()
        val safeTvId = tvId.trim().ifEmpty { "tv-${UUID.randomUUID().toString().take(8)}" }.take(128)
        val safeTvName = tvName.trim().ifEmpty { "Samsung TV" }.take(64)
        // Reuse existing pending request from the same tvId to avoid spam
        val existing = allRequests.values.firstOrNull {
            it.tvId == safeTvId && it.status == PairRequestStatus.PENDING
        }
        if (existing != null) return existing

        val now = clockMs()
        val ipKey = remoteIp.trim().ifEmpty { "unknown" }
        val deque = pairAttemptsByIp.getOrPut(ipKey) { ArrayDeque() }
        while (deque.isNotEmpty() && now - deque.first() > PAIR_RATE_WINDOW_MS) {
            deque.removeFirst()
        }
        if (deque.size >= MAX_PAIR_REQ_PER_IP_PER_MIN) {
            throw PairRateLimitException("Too many pairing requests from this IP; please wait a minute")
        }
        val activePendingCount = allRequests.values.count { it.status == PairRequestStatus.PENDING }
        if (activePendingCount >= MAX_ACTIVE_PENDING_REQUESTS) {
            throw PairRateLimitException("Too many pending pairing requests; approve or reject existing ones first")
        }
        deque.addLast(now)

        val request = PendingPairRequest(
            requestId = UUID.randomUUID().toString(),
            tvId = safeTvId,
            tvName = safeTvName,
            remoteIp = remoteIp,
            createdAtMs = now,
            status = PairRequestStatus.PENDING,
            issuedToken = null
        )
        allRequests[request.requestId] = request
        publishPendingRequestsLocked()
        return request
    }

    fun approvePendingRequest(requestId: String): PairedTvDevice? = synchronized(lock) {
        pruneRequestsLocked()
        val req = allRequests[requestId] ?: return null
        if (req.status != PairRequestStatus.PENDING) return null
        val device = upsertPairedDevice(req.tvId, req.tvName)
        allRequests[requestId] = req.copy(
            status = PairRequestStatus.APPROVED,
            issuedToken = device.token
        )
        publishPendingRequestsLocked()
        return device
    }

    fun rejectPendingRequest(requestId: String): Boolean = synchronized(lock) {
        pruneRequestsLocked()
        val req = allRequests[requestId] ?: return false
        if (req.status != PairRequestStatus.PENDING) return false
        allRequests[requestId] = req.copy(
            status = PairRequestStatus.REJECTED,
            issuedToken = null
        )
        publishPendingRequestsLocked()
        return true
    }

    /**
     * Checks status of a pending pairing request.
     * When APPROVED, returns the issued token ONCE and clears it from memory.
     */
    fun pollPendingRequest(requestId: String): PairStatusResult = synchronized(lock) {
        pruneRequestsLocked()
        val req = allRequests[requestId] ?: return PairStatusResult(PairRequestStatus.EXPIRED)
        return when (req.status) {
            PairRequestStatus.PENDING -> PairStatusResult(PairRequestStatus.PENDING)
            PairRequestStatus.APPROVED -> {
                val token = req.issuedToken
                // Clear token after first pickup
                if (token != null) {
                    allRequests[requestId] = req.copy(issuedToken = null)
                }
                PairStatusResult(PairRequestStatus.APPROVED, token = token)
            }
            PairRequestStatus.REJECTED -> PairStatusResult(PairRequestStatus.REJECTED)
            PairRequestStatus.EXPIRED -> PairStatusResult(PairRequestStatus.EXPIRED)
        }
    }

    fun validateAuthToken(token: String?): PairedTvDevice? = synchronized(lock) {
        if (token.isNullOrBlank()) return null
        val candidateHash = sha256Hex(token.trim())
        val matched = _pairedDevices.value.firstOrNull { device ->
            MessageDigest.isEqual(
                device.tokenHash.toByteArray(StandardCharsets.UTF_8),
                candidateHash.toByteArray(StandardCharsets.UTF_8)
            )
        } ?: return null

        val now = clockMs()
        if (now - matched.lastSeenAtMs > LAST_SEEN_PERSIST_INTERVAL_MS) {
            val updated = _pairedDevices.value.map {
                if (it.tvId == matched.tvId) it.copy(lastSeenAtMs = now) else it
            }
            _pairedDevices.value = updated
            savePairedDevices(updated)
        }
        return matched
    }

    fun pruneExpiredPendingRequests() = synchronized(lock) {
        pruneRequestsLocked()
    }

    fun revokeDevice(tvId: String): Boolean = synchronized(lock) {
        val current = _pairedDevices.value
        val filtered = current.filterNot { it.tvId == tvId }
        if (filtered.size == current.size) return false
        _pairedDevices.value = filtered
        savePairedDevices(filtered)
        streamTokens.invalidateByTvId(tvId)
        return true
    }

    fun pairedFingerprints(): List<String> = _pairedDevices.value.map { it.fingerprint() }

    private fun upsertPairedDevice(tvId: String, tvName: String): PairedTvDevice {
        val now = clockMs()
        val safeTvId = tvId.trim().ifEmpty { "tv-${UUID.randomUUID().toString().take(8)}" }.take(128)
        val safeTvName = tvName.trim().ifEmpty { "Samsung TV" }.take(64)
        val token = generateUrlSafeToken(32, random)
        val tokenHash = sha256Hex(token)
        val device = PairedTvDevice(
            tvId = safeTvId,
            tvName = safeTvName,
            tokenHash = tokenHash,
            token = token,
            pairedAtMs = now,
            lastSeenAtMs = now
        )
        val updated = _pairedDevices.value.filterNot { it.tvId == safeTvId } + device
        _pairedDevices.value = updated
        savePairedDevices(updated)
        return device
    }

    private fun pruneRequestsLocked() {
        val now = clockMs()
        val iter = allRequests.entries.iterator()
        while (iter.hasNext()) {
            val req = iter.next().value
            if (now - req.createdAtMs > PAIR_REQUEST_TTL_MS) {
                if (req.status == PairRequestStatus.PENDING) {
                    allRequests[req.requestId] = req.copy(status = PairRequestStatus.EXPIRED, issuedToken = null)
                } else if (now - req.createdAtMs > PAIR_REQUEST_TTL_MS * 2) {
                    iter.remove()
                }
            }
        }
        publishPendingRequestsLocked()
    }

    private fun publishPendingRequestsLocked() {
        _pendingRequests.value = allRequests.values
            .filter { it.status == PairRequestStatus.PENDING }
            .sortedByDescending { it.createdAtMs }
    }

    private fun loadOrCreateDeviceId(): String {
        val existing = storage.getString(KEY_DEVICE_ID)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        storage.putString(KEY_DEVICE_ID, created)
        return created
    }

    private fun loadPairedDevices(): List<PairedTvDevice> {
        val raw = storage.getString(KEY_PAIRED_DEVICES) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val tvId = obj.optString("tvId")
                    val tokenHash = obj.optString("tokenHash")
                    if (tvId.isNotBlank() && tokenHash.isNotBlank()) {
                        add(
                            PairedTvDevice(
                                tvId = tvId,
                                tvName = obj.optString("tvName", "Samsung TV"),
                                tokenHash = tokenHash,
                                token = obj.optString("token", ""),
                                pairedAtMs = obj.optLong("pairedAtMs", 0L),
                                lastSeenAtMs = obj.optLong("lastSeenAtMs", 0L)
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun savePairedDevices(devices: List<PairedTvDevice>) {
        val arr = JSONArray()
        for (d in devices) {
            arr.put(
                JSONObject().apply {
                    put("tvId", d.tvId)
                    put("tvName", d.tvName)
                    put("tokenHash", d.tokenHash)
                    put("pairedAtMs", d.pairedAtMs)
                    put("lastSeenAtMs", d.lastSeenAtMs)
                }
            )
        }
        storage.putString(KEY_PAIRED_DEVICES, arr.toString())
    }

    companion object {
        const val PIN_TTL_MS: Long = 5L * 60L * 1000L
        const val PIN_LOCKOUT_MS: Long = 60L * 1000L
        const val MAX_PIN_ATTEMPTS: Int = 5
        const val PAIR_REQUEST_TTL_MS: Long = 5L * 60L * 1000L
        const val PAIR_RATE_WINDOW_MS: Long = 60L * 1000L
        const val MAX_PAIR_REQ_PER_IP_PER_MIN: Int = 5
        const val MAX_ACTIVE_PENDING_REQUESTS: Int = 10
        const val LAST_SEEN_PERSIST_INTERVAL_MS: Long = 5L * 60L * 1000L

        private const val KEY_DEVICE_ID = "relay_device_id"
        private const val KEY_PAIRED_DEVICES = "relay_paired_devices"

        private val HEADER_TOKEN_REGEX = Regex(
            "(?i)(X-Nuvio-Token|Authorization)\\s*[:=]\\s*([^\\r\\n,;]+)"
        )
        private val JSON_SECRET_REGEX = Regex(
            "(?i)(\"(?:token|streamToken|issuedToken|pin|authorization|passkey|apikey)\"\\s*:\\s*\")([^\"]*)(\")"
        )
        private val STREAM_PATH_REGEX = Regex("(/stream/)([^/?#\\s]+)(/)")
        private val QUERY_SECRET_REGEX = Regex(
            "(?i)([?&](?:passkey|key|token|auth|pin|apikey)=)([^&\\s\"']+)"
        )
        private val ANNOUNCE_PASSKEY_REGEX = Regex(
            "(?i)(/announce/)([a-f0-9]{16,})"
        )
        private val MAGNET_TRACKER_REGEX = Regex(
            "(?i)([?&]tr=)([^&\\s\"']+)"
        )
        private val EXPANDED_V4_MAPPED_REGEX = Regex(
            "^(?:0{1,4}:){5}ffff:(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})$",
            RegexOption.IGNORE_CASE
        )

        fun generateUrlSafeToken(numBytes: Int = 32, random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(numBytes)
            random.nextBytes(bytes)
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        fun sha256Hex(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(StandardCharsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append(String.format(Locale.US, "%02x", b))
            }
            return sb.toString()
        }

        fun isPrivateLanIpv4(rawIp: String): Boolean {
            val ip = rawIp.removePrefix("/").substringBefore("%").trim().lowercase(Locale.US)
            if (ip.isEmpty()) return false
            if (ip == "::1" || ip == "0:0:0:0:0:0:0:1") return true
            if (ip.startsWith("::ffff:")) {
                return isPrivateIpv4Literal(ip.substring(7))
            }
            val expandedMapped = EXPANDED_V4_MAPPED_REGEX.matchEntire(ip)
            if (expandedMapped != null) {
                return isPrivateIpv4Literal(expandedMapped.groupValues[1])
            }
            if (ip.contains(':')) {
                val firstGroup = ip.substringBefore(':')
                if (firstGroup.isNotEmpty() && firstGroup.length <= 4 &&
                    firstGroup.all { it in '0'..'9' || it in 'a'..'f' }
                ) {
                    val v = firstGroup.toInt(16)
                    // IPv6 link-local fe80::/10 (fe80..febf)
                    if (v in 0xFE80..0xFEBF) return true
                    // IPv6 Unique Local Address fc00::/7 (fc00..fdff)
                    if (v in 0xFC00..0xFDFF) return true
                }
                // Check expanded loopback with leading zeros
                val groups = ip.split(':')
                if (groups.size == 8 && groups.all { g -> g.isNotEmpty() && g.length <= 4 && g.all { it in '0'..'9' || it in 'a'..'f' } }) {
                    val isLoopback = (0..6).all { groups[it].toInt(16) == 0 } && groups[7].toInt(16) == 1
                    if (isLoopback) return true
                }
                return false
            }
            return isPrivateIpv4Literal(ip)
        }

        private fun isPrivateIpv4Literal(candidate: String): Boolean {
            val parts = candidate.split(".")
            if (parts.size != 4) return false
            val octets = IntArray(4)
            for (i in 0 until 4) {
                val p = parts[i]
                if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return false
                val v = p.toIntOrNull() ?: return false
                if (v !in 0..255) return false
                octets[i] = v
            }
            val a = octets[0]
            val b = octets[1]
            return when {
                a == 127 -> true // loopback
                a == 10 -> true // 10.0.0.0/8
                a == 172 && b in 16..31 -> true // 172.16.0.0/12
                a == 192 && b == 168 -> true // 192.168.0.0/16
                else -> false
            }
        }

        fun redactSecrets(text: String): String {
            if (text.isEmpty()) return text
            val hasCandidate =
                text.contains("/stream/", ignoreCase = true) ||
                    text.contains("/announce/", ignoreCase = true) ||
                    text.contains("token", ignoreCase = true) ||
                    text.contains("auth", ignoreCase = true) ||
                    text.contains("pin", ignoreCase = true) ||
                    text.contains("passkey", ignoreCase = true) ||
                    text.contains("apikey", ignoreCase = true) ||
                    text.contains("key=", ignoreCase = true) ||
                    text.contains("tr=", ignoreCase = true)
            if (!hasCandidate) return text
            var result = HEADER_TOKEN_REGEX.replace(text) { m ->
                "${m.groupValues[1]}: [REDACTED]"
            }
            result = JSON_SECRET_REGEX.replace(result) { m ->
                "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}"
            }
            result = STREAM_PATH_REGEX.replace(result) { m ->
                "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}"
            }
            result = QUERY_SECRET_REGEX.replace(result) { m ->
                "${m.groupValues[1]}[REDACTED]"
            }
            result = ANNOUNCE_PASSKEY_REGEX.replace(result) { m ->
                "${m.groupValues[1]}[REDACTED]"
            }
            result = MAGNET_TRACKER_REGEX.replace(result) { m ->
                "${m.groupValues[1]}[REDACTED]"
            }
            return result
        }
    }
}

class PairRateLimitException(message: String) : RuntimeException(message)
