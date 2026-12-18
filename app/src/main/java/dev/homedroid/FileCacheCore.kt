package dev.homedroid

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Stat-validated file cache: avoids opening, reading, and re-parsing unchanged files on every
 * dashboard poll while immediately reflecting edits, atomic replacements, or deletions.
 *
 * Uses [BasicFileAttributes] (mtime, size, and inode [BasicFileAttributes.fileKey]) so even
 * same-millisecond atomic replacements invalidate cleanly.
 */
class StatFileCache<T>(private val maxEntries: Int = 128) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private data class Stamp(val mtime: Instant, val size: Long, val fileKey: Any?)
    private class Entry<T>(val stamp: Stamp, val value: T)

    private val entries = ConcurrentHashMap<String, Entry<T>>()
    private val evictLock = Any()

    /**
     * Returns the cached value for [file] (and optional [variant] when multiple parsers read the
     * same file) if its stat metadata is unchanged; otherwise calls [parse] and caches the result.
     * Returns null and evicts any stale entry when [file] is missing or not a regular file.
     */
    fun get(file: File, variant: String = "", parse: (File) -> T): T? {
        val key = keyFor(file.path, variant)
        val attrs = try {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        } catch (_: Exception) {
            entries.remove(key)
            return null
        }
        if (!attrs.isRegularFile) {
            entries.remove(key)
            return null
        }
        val stamp = Stamp(attrs.lastModifiedTime().toInstant(), attrs.size(), attrs.fileKey())
        val cached = entries[key]
        if (cached != null && cached.stamp == stamp) return cached.value
        val entry = Entry(stamp, parse(file))
        if (entries.containsKey(key)) {
            entries[key] = entry
        } else {
            synchronized(evictLock) {
                while (!entries.containsKey(key) && entries.size >= maxEntries) {
                    val drop = entries.keys.firstOrNull() ?: break
                    entries.remove(drop)
                }
                entries[key] = entry
            }
        }
        return entry.value
    }

    /** Removes every cached entry (all variants) for [file]. */
    fun invalidate(file: File) {
        val path = file.path
        val prefix = "$path\u0000"
        entries.remove(path)
        for (k in entries.keys) {
            if (k.startsWith(prefix)) entries.remove(k)
        }
    }

    fun clear() = entries.clear()

    internal fun size(): Int = entries.size

    private fun keyFor(path: String, variant: String): String =
        if (variant.isEmpty()) path else "$path\u0000$variant"
}

/**
 * Lock-free-read TTL cache for short-lived snapshots (such as device status) shared across
 * concurrent dashboard polls.
 */
class TtlCache<T>(private val ttlMs: Long) {
    init {
        require(ttlMs > 0) { "ttlMs must be positive" }
    }

    private class Snapshot<T>(val value: T, val atMs: Long)

    @Volatile private var snapshot: Snapshot<T>? = null

    fun get(nowMs: Long, compute: () -> T): T {
        val current = snapshot
        if (current != null && nowMs >= current.atMs && nowMs - current.atMs < ttlMs) {
            return current.value
        }
        return synchronized(this) {
            val again = snapshot
            if (again != null && nowMs >= again.atMs && nowMs - again.atMs < ttlMs) {
                again.value
            } else {
                val computed = compute()
                snapshot = Snapshot(computed, nowMs)
                computed
            }
        }
    }

    fun invalidate() {
        snapshot = null
    }
}
