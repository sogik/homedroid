package dev.homedroid

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FileCacheCoreTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun statCacheReturnsNullForMissingOrDirectoryWithoutParsing() {
        val cache = StatFileCache<String>()
        val calls = AtomicInteger(0)
        val missing = File(tmp.root, "nope.json")
        assertNull(cache.get(missing) { calls.incrementAndGet(); it.readText() })
        assertNull(cache.get(tmp.root) { calls.incrementAndGet(); it.readText() })
        assertEquals(0, calls.get())
    }

    @Test fun statCacheHitsUntilFileChangesOrIsDeleted() {
        val cache = StatFileCache<String>()
        val calls = AtomicInteger(0)
        val file = tmp.newFile("meta.json")
        file.writeText("v1")

        assertEquals("v1", cache.get(file) { calls.incrementAndGet(); it.readText() })
        assertEquals("v1", cache.get(file) { calls.incrementAndGet(); it.readText() })
        assertEquals(1, calls.get())

        // Different size -> immediate miss even within same millisecond.
        file.writeText("version-2")
        assertEquals("version-2", cache.get(file) { calls.incrementAndGet(); it.readText() })
        assertEquals(2, calls.get())

        // Same size, atomic replacement (new inode/fileKey) -> miss.
        val replacement = tmp.newFile("meta.tmp")
        replacement.writeText("version-3")
        Files.move(replacement.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        assertEquals("version-3", cache.get(file) { calls.incrementAndGet(); it.readText() })
        assertEquals(3, calls.get())

        // Deleted -> returns null and evicts.
        assertTrue(file.delete())
        assertNull(cache.get(file) { calls.incrementAndGet(); it.readText() })
        assertEquals(3, calls.get())

        // Recreated with original content -> re-parses.
        file.writeText("v1")
        assertEquals("v1", cache.get(file) { calls.incrementAndGet(); it.readText() })
        assertEquals(4, calls.get())
    }

    @Test fun statCacheInvalidateAndClearForceReparse() {
        val cache = StatFileCache<String>()
        val calls = AtomicInteger(0)
        val file = tmp.newFile("stamp")
        file.writeText("abc")

        assertEquals("abc", cache.get(file) { calls.incrementAndGet(); it.readText() })
        assertEquals(1, calls.get())

        cache.invalidate(file)
        assertEquals("abc", cache.get(file) { calls.incrementAndGet(); it.readText() })
        assertEquals(2, calls.get())

        cache.clear()
        assertEquals("abc", cache.get(file) { calls.incrementAndGet(); it.readText() })
        assertEquals(3, calls.get())
    }

    @Test fun statCacheCachesNullParseResultsWithoutRereading() {
        val cache = StatFileCache<String?>()
        val calls = AtomicInteger(0)
        val file = tmp.newFile("broken.json")
        file.writeText("{bad")

        assertNull(cache.get(file) { calls.incrementAndGet(); null })
        assertNull(cache.get(file) { calls.incrementAndGet(); null })
        assertEquals(1, calls.get())
    }

    @Test fun statCacheEnforcesMaxEntriesAndHandlesConcurrentAccess() {
        val cache = StatFileCache<String>(maxEntries = 4)
        val files = (1..8).map { i -> tmp.newFile("f$i").apply { writeText("val-$i") } }
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(16)
        val errors = AtomicInteger(0)
        try {
            repeat(16) { idx ->
                pool.submit {
                    try {
                        start.await()
                        for (f in files) {
                            val expected = "val-${f.name.removePrefix("f")}"
                            val got = cache.get(f) { it.readText() }
                            if (got != expected) errors.incrementAndGet()
                        }
                    } catch (_: Throwable) {
                        errors.incrementAndGet()
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertEquals(0, errors.get())
            assertTrue(cache.size() <= 4)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun statCacheSeparatesVariantsOnSameFileAndInvalidatesAll() {
        val cache = StatFileCache<String>()
        val calls = AtomicInteger(0)
        val file = tmp.newFile("config.ini")
        file.writeText("user=admin\npass=secret\n")

        assertEquals("admin", cache.get(file, variant = "user") { calls.incrementAndGet(); "admin" })
        assertEquals("secret", cache.get(file, variant = "pass") { calls.incrementAndGet(); "secret" })
        assertEquals("admin", cache.get(file, variant = "user") { calls.incrementAndGet(); "admin" })
        assertEquals("secret", cache.get(file, variant = "pass") { calls.incrementAndGet(); "secret" })
        assertEquals(2, calls.get())

        cache.invalidate(file)
        assertEquals("admin", cache.get(file, variant = "user") { calls.incrementAndGet(); "admin" })
        assertEquals("secret", cache.get(file, variant = "pass") { calls.incrementAndGet(); "secret" })
        assertEquals(4, calls.get())
    }

    @Test fun secretFileHasValidTracksCreationEditsAndDeletion() {
        val alpine = tmp.newFolder("alpine")
        val data = tmp.newFolder("data")
        val pattern = Regex("""^password=(.+)$""", RegexOption.MULTILINE)

        assertFalse(SecretFileCore.hasValid(alpine, data, "@data/creds.ini", pattern))

        val file = File(data, "creds.ini")
        file.writeText("password=s3cr3t!\n")
        assertTrue(SecretFileCore.hasValid(alpine, data, "@data/creds.ini", pattern))

        // Invalidated when content no longer matches.
        file.writeText("password=\n")
        assertFalse(SecretFileCore.hasValid(alpine, data, "@data/creds.ini", pattern))

        // Path escape rejected.
        assertFalse(SecretFileCore.hasValid(alpine, data, "@data/../alpine/creds.ini", pattern))

        // Deleted file returns false.
        file.writeText("password=ok\n")
        assertTrue(SecretFileCore.hasValid(alpine, data, "@data/creds.ini", pattern))
        assertTrue(file.delete())
        assertFalse(SecretFileCore.hasValid(alpine, data, "@data/creds.ini", pattern))
    }

    @Test fun secretFileHasValidRejectsSymlinkEscapeAndSeparatesPatternOptions() {
        val alpine = tmp.newFolder("alpine2")
        val data = tmp.newFolder("data2")
        val outside = tmp.newFile("outside").apply { writeText("password=leaked\n") }
        Files.createSymbolicLink(File(data, "link.ini").toPath(), outside.toPath())
        assertFalse(SecretFileCore.hasValid(alpine, data, "@data/link.ini", Regex("""^password=(.+)$""", RegexOption.MULTILINE)))

        val file = File(data, "multi.ini").apply { writeText("header=1\npass=secret\n") }
        assertTrue(SecretFileCore.hasValid(alpine, data, "@data/multi.ini", Regex("""^pass=(.+)$""", RegexOption.MULTILINE)))
        assertFalse(SecretFileCore.hasValid(alpine, data, "@data/multi.ini", Regex("""^pass=(.+)$""")))
    }

    @Test fun npmInstalledCacheReflectsUpdatesAndDeletions() {
        val alpine = tmp.newFolder("alpine-npm")
        val pkgDir = File(alpine, "usr/local/lib/node_modules/openmausbot").apply { mkdirs() }
        val pkgJson = File(pkgDir, "package.json")

        assertNull(AppUpdatesCore.readNpmInstalled(alpine, "openmausbot"))
        pkgJson.writeText("""{"name":"openmausbot","version":"1.0.0"}""")
        assertEquals("1.0.0", AppUpdatesCore.readNpmInstalled(alpine, "openmausbot"))

        pkgJson.writeText("""{"name":"openmausbot","version":"1.2.34"}""")
        assertEquals("1.2.34", AppUpdatesCore.readNpmInstalled(alpine, "openmausbot"))

        assertTrue(pkgJson.delete())
        assertNull(AppUpdatesCore.readNpmInstalled(alpine, "openmausbot"))
    }

    @Test fun minecraftApplyInvalidatesCachesForSameLengthUpdates() {
        val root = tmp.newFolder("mc-cache-invalidation")
        val s1 = MinecraftCore.apply(root, acceptEula = true, memoryMb = 1024, players = 10, viewDistance = 6, motd = "Alpha")
        assertEquals(1024, s1.memoryMb)
        assertEquals(10, s1.players)
        assertEquals(6, s1.viewDistance)
        assertEquals("Alpha", s1.motd)

        val s2 = MinecraftCore.apply(root, memoryMb = 2048, players = 20, viewDistance = 8, motd = "Bravo")
        assertEquals(2048, s2.memoryMb)
        assertEquals(20, s2.players)
        assertEquals(8, s2.viewDistance)
        assertEquals("Bravo", s2.motd)
    }

    @Test fun ttlCacheRespectsWindowInvalidationAndClockRegression() {
        val cache = TtlCache<Int>(ttlMs = 2000L)
        val calls = AtomicInteger(0)

        assertEquals(1, cache.get(1000L) { calls.incrementAndGet() })
        assertEquals(1, cache.get(2999L) { calls.incrementAndGet() })
        assertEquals(1, calls.get())

        // Exact boundary expires.
        assertEquals(2, cache.get(3000L) { calls.incrementAndGet() })
        assertEquals(2, calls.get())

        // Clock regression recomputes safely.
        assertEquals(3, cache.get(100L) { calls.incrementAndGet() })
        assertEquals(3, calls.get())

        // Explicit invalidate forces recompute within window.
        cache.invalidate()
        assertEquals(4, cache.get(200L) { calls.incrementAndGet() })
        assertEquals(4, calls.get())
    }

    @Test fun ttlCacheComputesOnceUnderConcurrentBurst() {
        val cache = TtlCache<Int>(ttlMs = 5000L)
        val calls = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        val values = IntArray(8)
        try {
            repeat(8) { i ->
                pool.submit {
                    start.await()
                    values[i] = cache.get(1000L) {
                        Thread.sleep(20)
                        calls.incrementAndGet()
                    }
                    done.countDown()
                }
            }
            start.countDown()
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertEquals(1, calls.get())
            assertTrue(values.all { it == 1 })
        } finally {
            pool.shutdownNow()
        }
    }
}
