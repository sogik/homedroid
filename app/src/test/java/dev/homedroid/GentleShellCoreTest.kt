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

    @Test fun serverCommandConfiguresTailnetAndOptionalSecretPathPhoneAccess() {
        val withPhone = GentleShellCore.serverCommand(phoneAccess = true)
        assertEquals("/bin/sh", withPhone[0])
        assertEquals("-ec", withPhone[1])
        assertTrue(withPhone[2].contains("GENTLE_SHELL_TAILSCALE=/tmp/homedroid-tailscale"))
        assertTrue(withPhone[2].contains("web-prefix"))
        assertTrue(withPhone[2].contains("--https=8443 --set-path=/ \"http://127.0.0.1:47472\$P\""))
        assertTrue(withPhone[2].contains("run --tailnet --web=${GentleShellCore.SERVER_PORT}"))

        val tailnetOnly = GentleShellCore.serverCommand(phoneAccess = false)
        assertTrue(tailnetOnly[2].contains("run --tailnet"))
        assertFalse(tailnetOnly[2].contains("--web="))
        assertFalse(tailnetOnly[2].contains("--https=8443"))
    }

    @Test fun stripGenericTailscaleRouteRemovesOnlyGentleShellServerEntry() {
        val initial = TailscaleServeCore.routesJson(
            listOf(
                TailscaleServeCore.Route("jellyfin", "tailnet", 8096, 8096),
                TailscaleServeCore.Route(GentleShellCore.SERVER_DAEMON, "tailnet", 47472, 8443),
            )
        )
        val cleaned = GentleShellCore.stripGenericTailscaleRoute(initial)
        assertEquals(
            listOf(TailscaleServeCore.Route("jellyfin", "tailnet", 8096, 8096)),
            TailscaleServeCore.parseRoutes(cleaned),
        )
    }
}
