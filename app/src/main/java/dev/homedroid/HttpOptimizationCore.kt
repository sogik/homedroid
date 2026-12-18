package dev.homedroid

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.GZIPOutputStream

/**
 * Pure HTTP transport optimization helpers (zero Android imports): gzip negotiation,
 * weak ETag / conditional GET validation, and HTTP/1.1 keep-alive eligibility for [Http].
 */
object HttpOptimizationCore {
    const val DEFAULT_GZIP_MIN_BYTES = 512

    /** Fast weak ETag (`W/"<crc32>-<len>"`) for conditional GETs on polled JSON endpoints. */
    fun weakEtag(body: ByteArray): String {
        val crc = CRC32().apply { update(body) }.value
        return "W/\"${crc.toString(16)}-${body.size}\""
    }

    /** RFC 9110 weak comparison for `If-None-Match` against [etag]. */
    fun etagMatches(ifNoneMatch: String?, etag: String): Boolean {
        if (ifNoneMatch.isNullOrBlank()) return false
        val target = etag.trim().removePrefix("W/")
        for (raw in ifNoneMatch.split(',')) {
            val candidate = raw.trim()
            if (candidate == "*") return true
            if (candidate.removePrefix("W/") == target) return true
        }
        return false
    }

    private val COMPRESSIBLE_EXACT = setOf(
        "application/json",
        "application/javascript",
        "text/javascript",
        "image/svg+xml",
    )

    /** True when [acceptEncoding] advertises `gzip` with a non-zero q-value. */
    fun acceptsGzip(acceptEncoding: String?): Boolean {
        if (acceptEncoding.isNullOrBlank()) return false
        for (rawPart in acceptEncoding.split(',')) {
            val parts = rawPart.split(';')
            val token = parts[0].trim().lowercase()
            if (token != "gzip") continue
            val qParam = parts.drop(1).firstOrNull { it.trim().lowercase().startsWith("q=") }
            if (qParam == null) return true
            val q = qParam.substringAfter('=').trim().toDoubleOrNull() ?: return false
            if (q > 0.0) return true
        }
        return false
    }

    /** True when [contentType] is text or JSON that benefits from gzip compression. */
    fun isCompressible(contentType: String): Boolean {
        val mime = contentType.substringBefore(';').trim().lowercase()
        return mime.startsWith("text/") || mime in COMPRESSIBLE_EXACT
    }

    /**
     * Returns gzipped bytes for [body] when the client accepts gzip, the MIME type is
     * compressible, the response is not already encoded, [body] meets [minBytes], and
     * compression actually shrinks the payload; null otherwise.
     */
    fun maybeGzip(
        body: ByteArray,
        contentType: String,
        acceptEncoding: String?,
        existingHeaders: Map<String, String>,
        minBytes: Int = DEFAULT_GZIP_MIN_BYTES,
    ): ByteArray? {
        if (body.size < minBytes) return null
        if (!acceptsGzip(acceptEncoding) || !isCompressible(contentType)) return null
        if (existingHeaders.keys.any { it.equals("content-encoding", ignoreCase = true) }) return null
        val out = ByteArrayOutputStream(body.size / 3 + 64)
        GZIPOutputStream(out).use { it.write(body) }
        val compressed = out.toByteArray()
        return if (compressed.size < body.size) compressed else null
    }

    /**
     * Decides whether [Http] may safely reuse the client TCP connection for another request.
     * Fails closed on framing uncertainty (unconsumed request body, streaming/chunked/upgrade,
     * protocol error statuses) and sheds idle keep-alive sockets when the thread pool is busy.
     */
    fun shouldKeepAlive(
        protocol: String,
        connectionHeader: String?,
        keepAliveEnabled: Boolean,
        requestCount: Int,
        maxRequests: Int,
        activeClients: Int,
        maxThreads: Int,
        bodyConsumed: Boolean,
        requestLength: Long,
        hasStream: Boolean,
        isChunked: Boolean,
        isUpgrade: Boolean,
        status: Int,
    ): Boolean {
        if (!keepAliveEnabled) return false
        if (requestCount >= maxRequests) return false
        if (activeClients > maxOf(1, maxThreads / 2)) return false
        if (hasStream || isChunked || isUpgrade) return false
        if (status == 400 || status == 413 || status >= 500) return false
        if (requestLength > 0L && !bodyConsumed) return false
        val tokens = connectionHeader.orEmpty()
            .split(',')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        if ("close" in tokens) return false
        return when (protocol) {
            "HTTP/1.1" -> true
            "HTTP/1.0" -> "keep-alive" in tokens
            else -> false
        }
    }
}
