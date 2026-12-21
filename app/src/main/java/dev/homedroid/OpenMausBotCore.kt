package dev.homedroid

import org.json.JSONObject
import java.net.URLEncoder

/**
 * Pure parsing, fallback URL construction, expiry logic, and JSON serialization for
 * OpenMausBot pairing codes. Zero Android imports so JVM unit tests run directly.
 */
object OpenMausBotCore {
    const val APP_ID = "openmausbot"
    const val DEFAULT_PORT = 8799

    data class Pairing(
        val id: String?,
        val code: String,
        val expiresAt: Long,
        val url: String?,
    )

    data class Status(
        val pairedCount: Int? = null,
        val code: String? = null,
        val url: String? = null,
        val expiresAt: Long? = null,
        val publicUrl: String? = null,
        val error: String? = null,
    ) {
        fun hasActiveCode(nowMs: Long = System.currentTimeMillis()): Boolean =
            !code.isNullOrBlank() && expiresAt != null && expiresAt > nowMs

        fun needsFirstPair(): Boolean = pairedCount == 0

        fun toJson(nowMs: Long = System.currentTimeMillis()): JSONObject {
            val o = JSONObject()
                .put("pairedCount", pairedCount ?: JSONObject.NULL)
                .put("needsPair", needsFirstPair())
            if (hasActiveCode(nowMs)) {
                val exp = checkNotNull(expiresAt)
                o.put("code", code)
                    .put("expiresAt", exp)
                    .put("remainingSec", ((exp - nowMs) / 1000L).coerceAtLeast(0L))
                if (!url.isNullOrBlank()) o.put("url", url)
            }
            if (!publicUrl.isNullOrBlank()) o.put("publicUrl", publicUrl)
            if (!error.isNullOrBlank()) o.put("error", error)
            return o
        }
    }

    /** Parses `GET /api/auth/sessions` and returns the session count, or null if malformed. */
    fun parseSessions(raw: String): Int? = try {
        val obj = JSONObject(raw)
        if (!obj.has("sessions") || obj.isNull("sessions")) null
        else obj.optJSONArray("sessions")?.length()
    } catch (_: Exception) {
        null
    }

    /** Parses `publicUrl` from `GET /api/auth/pairing`, or null if absent/malformed. */
    fun parsePublicUrl(raw: String): String? = try {
        val obj = JSONObject(raw)
        if (!obj.has("publicUrl") || obj.isNull("publicUrl")) null
        else obj.optString("publicUrl").trim().takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    /**
     * Parses `POST /api/auth/pairing` response. Returns null when `code` is blank or
     * `expiresAt` is missing/non-positive.
     */
    fun parsePairing(raw: String, tailscaleDns: String? = null, port: Int = DEFAULT_PORT): Pairing? = try {
        val obj = JSONObject(raw)
        val code = if (obj.isNull("code")) "" else obj.optString("code").trim()
        val expiresAt = obj.optLong("expiresAt", -1L)
        if (code.isEmpty() || expiresAt <= 0L) null
        else {
            val id = if (obj.isNull("id")) null else obj.optString("id").trim().takeIf { it.isNotEmpty() }
            val rawUrl = if (obj.isNull("url")) null else obj.optString("url").trim().takeIf { it.isNotEmpty() }
            Pairing(
                id = id,
                code = code,
                expiresAt = expiresAt,
                url = rawUrl ?: fallbackPairingUrl(code, tailscaleDns, port),
            )
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Builds `https://<tailscaleDns>:<port>/pair#code=<code>` when a Tailscale DNS name is
     * available (stripping any trailing dot), or null otherwise.
     */
    fun fallbackPairingUrl(code: String, tailscaleDns: String?, port: Int = DEFAULT_PORT): String? {
        val cleanCode = code.trim()
        val dns = tailscaleDns?.trim()?.trimEnd('.').orEmpty()
        if (cleanCode.isEmpty() || dns.isEmpty()) return null
        val encoded = URLEncoder.encode(cleanCode, "UTF-8").replace("+", "%20")
        return "https://$dns:$port/pair#code=$encoded"
    }
}
