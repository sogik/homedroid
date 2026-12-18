package dev.homedroid

import org.junit.Assert.*
import org.junit.Test

class GentleShellCoreTest {
    @Test fun parsesValidServerAndPhoneAccessSettings() {
        assertEquals(
            GentleShellCore.Settings(serverEnabled = true, phoneAccess = true),
            GentleShellCore.parseSettings("""{"serverEnabled":true,"phoneAccess":true}"""),
        )
        assertEquals(
            GentleShellCore.Settings(serverEnabled = true, phoneAccess = false),
            GentleShellCore.parseSettings("""{"serverEnabled":true,"phoneAccess":false}"""),
        )
        assertEquals(
            GentleShellCore.Settings(serverEnabled = true, phoneAccess = false),
            GentleShellCore.parseSettings("""{"serverEnabled":true}"""),
        )
        assertEquals(
            GentleShellCore.Settings(serverEnabled = false, phoneAccess = false),
            GentleShellCore.parseSettings("""{"serverEnabled":false}""", currentPhoneAccess = false),
        )
    }

    @Test fun rejectsMalformedOrNonBooleanSettings() {
        val badInputs = listOf(
            "",
            "not json",
            "{}",
            """{"serverEnabled":"true"}""",
            """{"serverEnabled":1}""",
            """{"serverEnabled":true,"phoneAccess":"yes"}""",
            """{"serverEnabled":true,"phoneAccess":null}""",
        )
        for (bad in badInputs) {
            try {
                GentleShellCore.parseSettings(bad)
                fail("expected IllegalArgumentException for: $bad")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test fun serverCommandConfiguresTailnetAndOptionalPhoneAccess() {
        val withPhone = GentleShellCore.serverCommand(phoneAccess = true)
        assertEquals("/bin/sh", withPhone[0])
        assertEquals("-ec", withPhone[1])
        assertTrue(withPhone[2].contains("GENTLE_SHELL_TAILSCALE=/tmp/homedroid-tailscale"))
        assertTrue(withPhone[2].contains("run --tailnet --web=${GentleShellCore.SERVER_PORT}"))

        val tailnetOnly = GentleShellCore.serverCommand(phoneAccess = false)
        assertTrue(tailnetOnly[2].contains("run --tailnet"))
        assertFalse(tailnetOnly[2].contains("--web="))
    }

    @Test fun syncTailscaleRouteAddsAndRemovesPhoneAccessWithoutTouchingOtherApps() {
        val initial = TailscaleServeCore.routesJson(
            listOf(TailscaleServeCore.Route("jellyfin", "tailnet", 8096, 8096))
        )
        val added = GentleShellCore.syncTailscaleRoute(initial, enablePhoneAccessRoute = true)
        val routes = TailscaleServeCore.parseRoutes(added)
        assertEquals(2, routes.size)
        assertEquals(TailscaleServeCore.Route("jellyfin", "tailnet", 8096, 8096), routes.first { it.app == "jellyfin" })
        assertEquals(
            TailscaleServeCore.Route(GentleShellCore.SERVER_DAEMON, "tailnet", 47472, 8443),
            routes.first { it.app == GentleShellCore.SERVER_DAEMON },
        )

        val removed = GentleShellCore.syncTailscaleRoute(added, enablePhoneAccessRoute = false)
        assertEquals(
            listOf(TailscaleServeCore.Route("jellyfin", "tailnet", 8096, 8096)),
            TailscaleServeCore.parseRoutes(removed),
        )
    }
}
