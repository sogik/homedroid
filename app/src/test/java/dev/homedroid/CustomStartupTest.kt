package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class CustomStartupTest {
    @Test
    fun emptyPathsAreSkipped() {
        assertNull(CustomStartup.spec(""))
        assertNull(CustomStartup.spec("   "))
    }

    @Test
    fun missingFileIsSkipped() {
        assertNull(CustomStartup.spec("/definitely/not/here/start.sh"))
    }

    @Test
    fun readableFileRunsThroughSh() {
        val f = File.createTempFile("hd-custom-startup", ".sh")
        try {
            f.writeText("#!/system/bin/sh\nexit 0\n")
            val spec = CustomStartup.spec(f.path)
            assertNotNull(spec)
            assertEquals(CustomStartup.NAME, spec!!.name)
            assertEquals(listOf("/system/bin/sh", f.path), spec.command)
        } finally {
            f.delete()
        }
    }
}