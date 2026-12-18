package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.net.Socket
import java.util.zip.GZIPInputStream

class HttpOptimizationTest {

    @Test fun acceptsGzipParsesTokensAndRejectsZeroWeight() {
        assertFalse(HttpOptimizationCore.acceptsGzip(null))
        assertFalse(HttpOptimizationCore.acceptsGzip(""))
        assertFalse(HttpOptimizationCore.acceptsGzip("br, deflate"))
        assertTrue(HttpOptimizationCore.acceptsGzip("gzip"))
        assertTrue(HttpOptimizationCore.acceptsGzip("deflate, GZIP, br"))
        assertTrue(HttpOptimizationCore.acceptsGzip("gzip;q=0.8, br;q=1.0"))
        assertFalse(HttpOptimizationCore.acceptsGzip("gzip;q=0"))
        assertFalse(HttpOptimizationCore.acceptsGzip("gzip; q=0.000, br"))
        assertFalse(HttpOptimizationCore.acceptsGzip("x-gzip-custom"))
    }

    @Test fun isCompressibleMatchesTextAndJsonOnly() {
        assertTrue(HttpOptimizationCore.isCompressible("application/json"))
        assertTrue(HttpOptimizationCore.isCompressible("application/json; charset=utf-8"))
        assertTrue(HttpOptimizationCore.isCompressible("text/html; charset=utf-8"))
        assertTrue(HttpOptimizationCore.isCompressible("text/plain"))
        assertTrue(HttpOptimizationCore.isCompressible("application/javascript"))
        assertTrue(HttpOptimizationCore.isCompressible("image/svg+xml"))
        assertFalse(HttpOptimizationCore.isCompressible("image/png"))
        assertFalse(HttpOptimizationCore.isCompressible("application/octet-stream"))
        assertFalse(HttpOptimizationCore.isCompressible("video/mp4"))
    }

    @Test fun maybeGzipRespectsThresholdExistingEncodingAndRatio() {
        val small = """{"ok":true}""".toByteArray()
        assertNull(HttpOptimizationCore.maybeGzip(small, "application/json", "gzip", emptyMap()))

        val big = sampleOverviewPayload()
        assertNull(HttpOptimizationCore.maybeGzip(big, "application/json", null, emptyMap()))
        assertNull(HttpOptimizationCore.maybeGzip(big, "image/png", "gzip", emptyMap()))
        assertNull(HttpOptimizationCore.maybeGzip(big, "application/json", "gzip", mapOf("Content-Encoding" to "gzip")))
        assertNull(HttpOptimizationCore.maybeGzip(big, "application/json", "gzip", mapOf("content-encoding" to "br")))

        val gz = HttpOptimizationCore.maybeGzip(big, "application/json", "gzip, br", emptyMap())
        assertNotNull(gz)
        assertTrue("expected substantial gzip savings (${gz!!.size} vs ${big.size})", gz.size < big.size / 3)
        val roundTrip = GZIPInputStream(ByteArrayInputStream(gz)).use { it.readBytes() }
        assertArrayEquals(big, roundTrip)
    }

    @Test fun shouldKeepAliveChecksProtocolLimitsAndBodyState() {
        assertTrue(
            HttpOptimizationCore.shouldKeepAlive(
                protocol = "HTTP/1.1", connectionHeader = null, keepAliveEnabled = true,
                requestCount = 1, maxRequests = 64, activeClients = 4, maxThreads = 32,
                bodyConsumed = false, requestLength = 0, hasStream = false, isChunked = false,
                isUpgrade = false, status = 200,
            ),
        )
        // Disabled -> false
        assertFalse(
            HttpOptimizationCore.shouldKeepAlive(
                protocol = "HTTP/1.1", connectionHeader = null, keepAliveEnabled = false,
                requestCount = 1, maxRequests = 64, activeClients = 1, maxThreads = 32,
                bodyConsumed = false, requestLength = 0, hasStream = false, isChunked = false,
                isUpgrade = false, status = 200,
            ),
        )
        // Explicit close -> false
        assertFalse(
            HttpOptimizationCore.shouldKeepAlive(
                protocol = "HTTP/1.1", connectionHeader = "close", keepAliveEnabled = true,
                requestCount = 1, maxRequests = 64, activeClients = 1, maxThreads = 32,
                bodyConsumed = false, requestLength = 0, hasStream = false, isChunked = false,
                isUpgrade = false, status = 200,
            ),
        )
        // HTTP/1.0 requires explicit keep-alive
        assertFalse(
            HttpOptimizationCore.shouldKeepAlive(
                protocol = "HTTP/1.0", connectionHeader = null, keepAliveEnabled = true,
                requestCount = 1, maxRequests = 64, activeClients = 1, maxThreads = 32,
                bodyConsumed = false, requestLength = 0, hasStream = false, isChunked = false,
                isUpgrade = false, status = 200,
            ),
        )
        assertTrue(
            HttpOptimizationCore.shouldKeepAlive(
                protocol = "HTTP/1.0", connectionHeader = "keep-alive", keepAliveEnabled = true,
                requestCount = 1, maxRequests = 64, activeClients = 1, maxThreads = 32,
                bodyConsumed = false, requestLength = 0, hasStream = false, isChunked = false,
                isUpgrade = false, status = 200,
            ),
        )
        // Unconsumed request body -> false (prevents framing desync)
        assertFalse(
            HttpOptimizationCore.shouldKeepAlive(
                protocol = "HTTP/1.1", connectionHeader = null, keepAliveEnabled = true,
                requestCount = 1, maxRequests = 64, activeClients = 1, maxThreads = 32,
                bodyConsumed = false, requestLength = 16, hasStream = false, isChunked = false,
                isUpgrade = false, status = 200,
            ),
        )
        // Pool saturation -> false (shed idle connections)
        assertFalse(
            HttpOptimizationCore.shouldKeepAlive(
                protocol = "HTTP/1.1", connectionHeader = null, keepAliveEnabled = true,
                requestCount = 1, maxRequests = 64, activeClients = 17, maxThreads = 32,
                bodyConsumed = false, requestLength = 0, hasStream = false, isChunked = false,
                isUpgrade = false, status = 200,
            ),
        )
        // Max requests reached -> false
        assertFalse(
            HttpOptimizationCore.shouldKeepAlive(
                protocol = "HTTP/1.1", connectionHeader = null, keepAliveEnabled = true,
                requestCount = 64, maxRequests = 64, activeClients = 1, maxThreads = 32,
                bodyConsumed = false, requestLength = 0, hasStream = false, isChunked = false,
                isUpgrade = false, status = 200,
            ),
        )
    }

    @Test fun serverCompressesJsonOverSocketWhenClientAcceptsGzip() {
        val rawPayload = sampleOverviewPayload()
        val http = Http(0, threads = 4) { Response(200, rawPayload, "application/json") }
        http.start()
        try {
            Socket("127.0.0.1", http.localPort).use { c ->
                c.soTimeout = 4000
                c.getOutputStream().write(
                    "GET /api/overview HTTP/1.1\r\nHost: phone\r\nAccept-Encoding: gzip, deflate\r\n\r\n".toByteArray(),
                )
                val (head, body) = readOneResponse(BufferedInputStream(c.getInputStream()))
                assertTrue(head.contains("Content-Encoding: gzip"))
                assertTrue(head.contains("Vary: Accept-Encoding"))
                assertTrue(head.contains("Content-Length: ${body.size}"))
                assertTrue(body.size < rawPayload.size / 3)
                val decoded = GZIPInputStream(ByteArrayInputStream(body)).use { it.readBytes() }
                assertArrayEquals(rawPayload, decoded)
            }
        } finally {
            http.stop()
        }
    }

    @Test fun serverReusesSingleSocketWhenKeepAliveEnabledAndClosesOnUnconsumedBody() {
        var calls = 0
        val http = Http(0, threads = 8, keepAlive = true) { r ->
            calls++
            if (r.path == "/read-body") {
                Response.json(JSONObject().put("len", r.body.size).put("n", calls))
            } else {
                Response.json(JSONObject().put("path", r.path).put("n", calls))
            }
        }
        http.start()
        try {
            // 3 sequential requests on ONE socket, then explicit Connection: close.
            Socket("127.0.0.1", http.localPort).use { c ->
                c.soTimeout = 4000
                val out = c.getOutputStream()
                val inp = BufferedInputStream(c.getInputStream())

                out.write("GET /a HTTP/1.1\r\nHost: phone\r\n\r\n".toByteArray())
                out.flush()
                val (h1, b1) = readOneResponse(inp)
                assertTrue(h1.contains("Connection: keep-alive"))
                assertEquals("/a", JSONObject(String(b1)).getString("path"))

                out.write("POST /read-body HTTP/1.1\r\nHost: phone\r\nContent-Length: 5\r\n\r\nhello".toByteArray())
                out.flush()
                val (h2, b2) = readOneResponse(inp)
                assertTrue(h2.contains("Connection: keep-alive"))
                assertEquals(5, JSONObject(String(b2)).getInt("len"))

                out.write("GET /c HTTP/1.1\r\nHost: phone\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                val (h3, b3) = readOneResponse(inp)
                assertTrue(h3.contains("Connection: close"))
                assertEquals("/c", JSONObject(String(b3)).getString("path"))
                assertEquals(-1, inp.read())
            }

            // Unconsumed POST body forces Connection: close.
            Socket("127.0.0.1", http.localPort).use { c ->
                c.soTimeout = 4000
                val out = c.getOutputStream()
                val inp = BufferedInputStream(c.getInputStream())
                out.write("POST /ignore-body HTTP/1.1\r\nHost: phone\r\nContent-Length: 4\r\n\r\nabcd".toByteArray())
                out.flush()
                val (h, _) = readOneResponse(inp)
                assertTrue(h.contains("Connection: close"))
                assertEquals(-1, inp.read())
            }
        } finally {
            http.stop()
        }
    }

    @Test fun partialBodyToFailureStillClosesKeepAliveConnection() {
        val http = Http(0, threads = 4, keepAlive = true) { r ->
            try {
                r.bodyTo(object : java.io.OutputStream() {
                    override fun write(b: Int) { throw java.io.IOException("disk full") }
                    override fun write(b: ByteArray, off: Int, len: Int) { throw java.io.IOException("disk full") }
                })
                Response.ok()
            } catch (_: java.io.IOException) {
                Response.error(409, "storage error")
            }
        }
        http.start()
        try {
            Socket("127.0.0.1", http.localPort).use { c ->
                c.soTimeout = 4000
                val out = c.getOutputStream()
                val inp = BufferedInputStream(c.getInputStream())
                val body = ByteArray(128 * 1024) { 'a'.code.toByte() }
                out.write("POST /upload HTTP/1.1\r\nHost: phone\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray())
                out.write(body, 0, 1024)
                out.flush()
                val (head, _) = readOneResponse(inp)
                assertTrue("must close after incomplete bodyTo: $head", head.contains("Connection: close"))
            }
        } finally {
            http.stop()
        }
    }

    @Test fun weakEtagAndIfNoneMatchFollowWeakComparisonRules() {
        val a = """{"modules":[{"id":"jellyfin","state":"running"}]}""".toByteArray()
        val b = """{"modules":[{"id":"jellyfin","state":"stopped"}]}""".toByteArray()
        val tagA = HttpOptimizationCore.weakEtag(a)
        val tagB = HttpOptimizationCore.weakEtag(b)
        assertTrue(tagA.startsWith("W/\""))
        assertEquals(tagA, HttpOptimizationCore.weakEtag(a.copyOf()))
        assertNotEquals(tagA, tagB)

        assertTrue(HttpOptimizationCore.etagMatches(tagA, tagA))
        assertTrue(HttpOptimizationCore.etagMatches(tagA.removePrefix("W/"), tagA))
        assertTrue(HttpOptimizationCore.etagMatches("W/\"other\", $tagA", tagA))
        assertTrue(HttpOptimizationCore.etagMatches("*", tagA))
        assertFalse(HttpOptimizationCore.etagMatches(tagB, tagA))
        assertFalse(HttpOptimizationCore.etagMatches(null, tagA))
        assertFalse(HttpOptimizationCore.etagMatches("", tagA))
    }

    @Test fun serverReturns304NotModifiedOnMatchingEtagOverKeepAlive() {
        var version = 1
        val http = Http(0, threads = 4, keepAlive = true) {
            Response.json(JSONObject().put("version", version).put("pad", "x".repeat(600)), etag = true)
        }
        http.start()
        try {
            Socket("127.0.0.1", http.localPort).use { c ->
                c.soTimeout = 4000
                val out = c.getOutputStream()
                val inp = BufferedInputStream(c.getInputStream())

                out.write("GET /api/modules HTTP/1.1\r\nHost: phone\r\nAccept-Encoding: gzip\r\n\r\n".toByteArray())
                out.flush()
                val (h1, b1) = readOneResponse(inp)
                assertTrue(h1.startsWith("HTTP/1.1 200 OK"))
                assertTrue(h1.contains("Cache-Control: private, no-cache"))
                assertTrue(h1.contains("Content-Encoding: gzip"))
                assertTrue(b1.isNotEmpty())
                val etag = h1.lineSequence()
                    .first { it.startsWith("ETag:", ignoreCase = true) }
                    .substringAfter(':').trim()

                // Same state -> 304 Not Modified, 0-byte body, no gzip, socket stays open.
                out.write("GET /api/modules HTTP/1.1\r\nHost: phone\r\nAccept-Encoding: gzip\r\nIf-None-Match: $etag\r\n\r\n".toByteArray())
                out.flush()
                val (h2, b2) = readOneResponse(inp)
                assertTrue(h2.startsWith("HTTP/1.1 304 Not Modified"))
                assertTrue(h2.contains("Content-Length: 0"))
                assertFalse(h2.contains("Content-Encoding:", ignoreCase = true))
                assertTrue(h2.contains("Connection: keep-alive"))
                assertEquals(0, b2.size)

                // State changes -> 200 OK with fresh ETag and new body.
                version = 2
                out.write("GET /api/modules HTTP/1.1\r\nHost: phone\r\nIf-None-Match: $etag\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                val (h3, b3) = readOneResponse(inp)
                assertTrue(h3.startsWith("HTTP/1.1 200 OK"))
                assertEquals(2, JSONObject(String(b3)).getInt("version"))
            }
        } finally {
            http.stop()
        }
    }

    @Test fun readStartsHeaderBudgetAfterFirstByteArrives() {
        val raw = "GET /ok HTTP/1.1\r\nHost: phone\r\n\r\n".toByteArray()
        var firstByteSignaled = false
        val http = Http(0) { Response.ok() }
        val req = http.read(ByteArrayInputStream(raw), "127.0.0.1") { firstByteSignaled = true }
        assertNotNull(req)
        assertTrue(firstByteSignaled)
        assertEquals("/ok", req!!.path)
        assertNull(http.read(ByteArrayInputStream(byteArrayOf()), "127.0.0.1") { fail("should not signal on EOF") })
    }

    private fun readOneResponse(inp: BufferedInputStream): Pair<String, ByteArray> {
        val headBuf = StringBuilder()
        var prev3 = 0
        var prev2 = 0
        var prev1 = 0
        while (true) {
            val c = inp.read()
            assertTrue("unexpected EOF in headers", c >= 0)
            headBuf.append(c.toChar())
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && c == '\n'.code) break
            prev3 = prev2; prev2 = prev1; prev1 = c
        }
        val head = headBuf.toString()
        val len = head.lineSequence()
            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
            ?.substringAfter(':')?.trim()?.toInt() ?: 0
        val body = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = inp.read(body, read, len - read)
            assertTrue("unexpected EOF in body", n >= 0)
            read += n
        }
        return head to body
    }

    private fun sampleOverviewPayload(): ByteArray {
        val apps = JSONArray()
        repeat(25) { i ->
            apps.put(
                JSONObject()
                    .put("id", "app-$i")
                    .put("name", "Catalog App $i")
                    .put("description", "Self-hosted service running inside Alpine proot on Android.")
                    .put("port", 8000 + i)
                    .put("installed", i % 3 == 0)
                    .put("enabled", true)
                    .put("state", if (i % 3 == 0) "running" else "stopped")
                    .put("size", "45 MB")
                    .put("services", JSONArray().put("app-$i")),
            )
        }
        return JSONObject()
            .put("status", JSONObject().put("model", "Pixel").put("battery", 85).put("ramFreeMb", 2048))
            .put("modules", JSONObject().put("apps", apps))
            .toString()
            .toByteArray()
    }
}
