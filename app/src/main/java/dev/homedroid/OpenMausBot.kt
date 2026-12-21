package dev.homedroid

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Non-blocking cached loopback client for OpenMausBot's pairing API (http://127.0.0.1:8799).
 *
 * Polled endpoints (`GET /api/modules`) MUST call [cachedStatus], which never performs HTTP I/O
 * synchronously and refreshes on a background daemon thread when stale.
 */
object OpenMausBot {
    private const val BASE_URL = "http://127.0.0.1:${OpenMausBotCore.DEFAULT_PORT}"
    private const val TIMEOUT_MS = 1500
    private const val CACHE_TTL_MS = 8_000L
    private const val AUTO_FAIL_BACKOFF_MS = 30_000L

    private data class CacheEntry(
        val status: OpenMausBotCore.Status = OpenMausBotCore.Status(),
        val updatedAtMs: Long = 0L,
        val autoMinted: Boolean = false,
        val lastAutoFailMs: Long = 0L,
        val generation: Long = 0L,
    )

    private val cache = AtomicReference(CacheEntry())
    private val refreshing = AtomicBoolean(false)

    /** Returns the cached status immediately and triggers a background refresh if stale. */
    fun cachedStatus(tailscaleDns: String?): OpenMausBotCore.Status {
        val now = System.currentTimeMillis()
        val entry = cache.get()
        if (now - entry.updatedAtMs >= CACHE_TTL_MS && refreshing.compareAndSet(false, true)) {
            Thread({
                try {
                    refresh(tailscaleDns)
                } finally {
                    refreshing.set(false)
                }
            }, "homedroid-openmausbot-pair").apply {
                isDaemon = true
                start()
            }
        }
        return sanitize(entry, tailscaleDns, now)
    }

    /** Clears cached pairing state (call when OpenMausBot is stopped, cleared, or removed). */
    fun clearCache() {
        cache.updateAndGet { prev -> CacheEntry(generation = prev.generation + 1L) }
    }

    /**
     * Synchronously requests a new pairing code from OpenMausBot's loopback API and caches it
     * as a manual pairing (kept visible until expiry even when devices are already paired).
     */
    fun createPairing(tailscaleDns: String?): OpenMausBotCore.Status {
        val now = System.currentTimeMillis()
        val prev = cache.get()
        val body = request("POST", "/api/auth/pairing", """{"label":"Homedroid"}""")
            ?: return prev.status.copy(error = "Could not reach OpenMausBot")
        val pairing = OpenMausBotCore.parsePairing(body, tailscaleDns)
            ?: return prev.status.copy(error = "Invalid pairing response from OpenMausBot")
        val nextStatus = OpenMausBotCore.Status(
            pairedCount = prev.status.pairedCount,
            code = pairing.code,
            url = pairing.url,
            expiresAt = pairing.expiresAt,
            publicUrl = prev.status.publicUrl,
            error = null,
        )
        cache.set(
            CacheEntry(
                status = nextStatus,
                updatedAtMs = now,
                autoMinted = false,
                lastAutoFailMs = 0L,
                generation = prev.generation + 1L,
            ),
        )
        return sanitize(cache.get(), tailscaleDns, now)
    }

    private fun refresh(tailscaleDns: String?) {
        val startEntry = cache.get()
        val now = System.currentTimeMillis()
        val sessionsRaw = request("GET", "/api/auth/sessions")
        val pairedCount = sessionsRaw?.let { OpenMausBotCore.parseSessions(it) }
        val pairingRaw = request("GET", "/api/auth/pairing")
        val publicUrl = pairingRaw?.let { OpenMausBotCore.parsePublicUrl(it) } ?: startEntry.status.publicUrl

        var code = startEntry.status.code
        var url = startEntry.status.url
        var expiresAt = startEntry.status.expiresAt
        var autoMinted = startEntry.autoMinted
        var lastAutoFailMs = startEntry.lastAutoFailMs
        var error: String? = if (sessionsRaw == null) "Could not reach OpenMausBot" else null

        val active = code != null && expiresAt != null && expiresAt > now
        if (!active || (autoMinted && (pairedCount ?: 0) > 0)) {
            code = null
            url = null
            expiresAt = null
            autoMinted = false
        }

        if (pairedCount == 0 && code == null && now - lastAutoFailMs >= AUTO_FAIL_BACKOFF_MS) {
            val mintedRaw = request("POST", "/api/auth/pairing", "{}")
            val minted = mintedRaw?.let { OpenMausBotCore.parsePairing(it, tailscaleDns) }
            if (minted != null) {
                code = minted.code
                url = minted.url
                expiresAt = minted.expiresAt
                autoMinted = true
                lastAutoFailMs = 0L
                error = null
            } else {
                lastAutoFailMs = now
                error = if (mintedRaw == null) "Could not create pairing code" else "Invalid pairing response"
            }
        }

        val nextStatus = OpenMausBotCore.Status(
            pairedCount = pairedCount ?: startEntry.status.pairedCount,
            code = code,
            url = url,
            expiresAt = expiresAt,
            publicUrl = publicUrl,
            error = error,
        )
        // Do not clobber a manual pairing or clearCache() that ran while HTTP was in flight.
        cache.compareAndSet(
            startEntry,
            CacheEntry(
                status = nextStatus,
                updatedAtMs = System.currentTimeMillis(),
                autoMinted = autoMinted,
                lastAutoFailMs = lastAutoFailMs,
                generation = startEntry.generation,
            ),
        )
    }

    private fun sanitize(entry: CacheEntry, tailscaleDns: String?, nowMs: Long): OpenMausBotCore.Status {
        val st = entry.status
        val dropCode = !st.hasActiveCode(nowMs) || (entry.autoMinted && (st.pairedCount ?: 0) > 0)
        if (dropCode) return st.copy(code = null, url = null, expiresAt = null)
        val url = st.url?.takeIf { it.isNotBlank() }
            ?: OpenMausBotCore.fallbackPairingUrl(st.code.orEmpty(), tailscaleDns)
        return st.copy(url = url)
    }

    private fun request(method: String, path: String, jsonBody: String? = null): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$BASE_URL$path").openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
            }
            if (jsonBody != null) {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
