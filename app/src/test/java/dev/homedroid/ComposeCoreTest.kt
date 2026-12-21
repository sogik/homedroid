package dev.homedroid

import org.junit.Assert.*
import org.junit.Test

class ComposeCoreTest {
    @Test fun parsesMultiServiceComposeWithMapAndListSyntax() {
        val yaml = """
            services:
              db:
                image: valkey/valkey:8.1-alpine
                ports:
                  - "6379:6379"
                volumes:
                  - valkey_data:/data
                environment:
                  VALKEY_LOGLEVEL: notice
                restart: always
              web:
                image: ghcr.io/example/web:1.2.3
                command: ["node", "server.js", "--port", "3000"]
                working_dir: /app
                ports:
                  - "127.0.0.1:8088:3000/tcp"
                environment:
                  - PORT=3000
                  - REDIS_URL=redis://127.0.0.1:6379
                volumes:
                  - ./config:/app/config:ro
                depends_on:
                  - db
        """.trimIndent()

        val svcs = ComposeCore.parseCompose(yaml)
        assertEquals(2, svcs.size)

        val db = svcs[0]
        assertEquals("db", db.name)
        assertEquals("valkey/valkey:8.1-alpine", db.image)
        assertEquals(mapOf("VALKEY_LOGLEVEL" to "notice"), db.env)
        assertEquals(listOf(ComposeCore.VolumeMount("valkey_data", "/data", false)), db.volumes)
        assertEquals(listOf(ComposeCore.PortMapping(6379, 6379, "6379:6379")), db.ports)
        assertEquals("always", db.restart)

        val web = svcs[1]
        assertEquals("web", web.name)
        assertEquals(listOf("node", "server.js", "--port", "3000"), web.command)
        assertEquals("/app", web.workingDir)
        assertEquals(mapOf("PORT" to "3000", "REDIS_URL" to "redis://127.0.0.1:6379"), web.env)
        assertEquals(listOf(ComposeCore.VolumeMount("./config", "/app/config", true)), web.volumes)
        assertEquals(listOf(ComposeCore.PortMapping(8088, 3000, "127.0.0.1:8088:3000/tcp")), web.ports)
        assertEquals(listOf("db"), web.dependsOn)
    }

    @Test fun rejectsInvalidComposeInputs() {
        val cases = listOf(
            "",
            "version: '3'\n",
            "services:\n  app:\n    ports:\n      - 8080:80\n",
            "services:\n  app:\n    image: alpine:3.21\n    volumes:\n      - ../escape:/data\n",
            "services:\n  app:\n    image: alpine:3.21\n    volumes:\n      - data:relative/path\n",
            "services:\n  a:\n    image: alpine:3.21\n    depends_on:\n      - missing\n",
            "services:\n  a:\n    image: alpine:3.21\n    depends_on:\n      - b\n  b:\n    image: alpine:3.21\n    depends_on:\n      - a\n",
        )
        for (bad in cases) {
            try {
                ComposeCore.parseCompose(bad)
                fail("Expected IllegalArgumentException for:\n$bad")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test fun resolvesHostVolumesAndRoundTripsJson() {
        assertEquals("/data/stacks/demo/volumes/pgdata", ComposeCore.resolveHostVolume("/data/stacks/demo", "pgdata"))
        assertEquals("/data/stacks/demo/volumes/cfg_app", ComposeCore.resolveHostVolume("/data/stacks/demo", "./cfg/app"))
        assertEquals("/srv/shared", ComposeCore.resolveHostVolume("/data/stacks/demo", "/srv/shared"))

        val stack = ComposeCore.StackDef(
            id = "demo",
            name = "Demo Stack",
            yaml = "services:\n  app:\n    image: nginx:1.27-alpine\n",
            enabled = true,
            services = ComposeCore.parseCompose("services:\n  app:\n    image: nginx:1.27-alpine\n"),
            createdAt = 1700000000L,
        )
        assertEquals(stack, ComposeCore.fromJson(ComposeCore.toJson(stack)))
    }

    @Test fun detectsGuestEnvBinaryIncludingDanglingSymlinksAndScratchRootfs() {
        val scratchDir = java.nio.file.Files.createTempDirectory("compose-scratch").toFile()
        val alpineDir = java.nio.file.Files.createTempDirectory("compose-alpine").toFile()
        val regularDir = java.nio.file.Files.createTempDirectory("compose-regular").toFile()
        try {
            assertFalse(ComposeCore.hasGuestEnvBinary(scratchDir))

            val alpineUsrBin = java.io.File(alpineDir, "usr/bin").apply { mkdirs() }
            java.nio.file.Files.createSymbolicLink(
                java.io.File(alpineUsrBin, "env").toPath(),
                java.nio.file.Paths.get("/bin/busybox"),
            )
            assertTrue(ComposeCore.hasGuestEnvBinary(alpineDir))

            val regularUsrBin = java.io.File(regularDir, "usr/bin").apply { mkdirs() }
            java.io.File(regularUsrBin, "env").writeText("")
            assertTrue(ComposeCore.hasGuestEnvBinary(regularDir))
        } finally {
            scratchDir.deleteRecursively()
            alpineDir.deleteRecursively()
            regularDir.deleteRecursively()
        }
    }

    @Test fun resolvesProcessEnvForStandardAndScratchImages() {
        val procEnv = mapOf("PROOT_LOADER" to "/app/lib/libproot-loader.so", "PROOT_TMP_DIR" to "/tmp")
        val imageEnv = mapOf("PATH" to "/usr/bin:/bin", "WHOAMI_PORT_NUMBER" to "80", "PROOT_LOADER" to "spoof")
        val serviceEnv = mapOf("WHOAMI_PORT_NUMBER" to "8088", "CUSTOM" to "yes")

        assertEquals(procEnv, ComposeCore.resolveProcessEnv(procEnv, imageEnv, serviceEnv, useEnvBinary = true))

        val scratchEnv = ComposeCore.resolveProcessEnv(procEnv, imageEnv, serviceEnv, useEnvBinary = false)
        assertEquals("8088", scratchEnv["WHOAMI_PORT_NUMBER"])
        assertEquals("yes", scratchEnv["CUSTOM"])
        assertEquals("/usr/bin:/bin", scratchEnv["PATH"])
        assertEquals("/app/lib/libproot-loader.so", scratchEnv["PROOT_LOADER"])
        assertEquals("/tmp", scratchEnv["PROOT_TMP_DIR"])
    }
}
