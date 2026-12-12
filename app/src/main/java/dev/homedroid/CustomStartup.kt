package dev.homedroid

import java.io.File

/**
 * A user-supplied startup script, run as a supervised daemon like any other module. The
 * [Supervisor] starts it when the server starts (boot or app update, via [BootReceiver]) and
 * restarts it with backoff if it exits, so a phone's own init script survives reboots and
 * updates instead of having to be relaunched by hand.
 */
object CustomStartup {
    /** Daemon and log-file name. */
    const val NAME = "custom-startup"

    /**
     * The [Spec] that runs [scriptPath], or null when it should be skipped: empty, or not a
     * readable regular file. Run through /system/bin/sh because Android blocks execve() of app
     * data, while a shell only needs to read the script — the same reason [Alpine] maps binaries
     * with mmap(PROT_EXEC) rather than execve(). The script needs no executable bit.
     */
    fun spec(scriptPath: String): Spec? {
        val path = scriptPath.trim()
        if (path.isEmpty()) return null
        val file = File(path)
        if (!file.isFile || !file.canRead()) return null
        return Spec(NAME, listOf("/system/bin/sh", path))
    }
}