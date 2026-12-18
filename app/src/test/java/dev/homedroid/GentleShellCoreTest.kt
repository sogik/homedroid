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

    @Test fun serverCommandConfiguresLocalAndOptionalSecretPathPhoneAccess() {
        val withPhone = GentleShellCore.serverCommand(phoneAccess = true)
        assertEquals("/bin/sh", withPhone[0])
        assertEquals("-ec", withPhone[1])
        assertTrue(withPhone[2].contains("GENTLE_SHELL_TAILSCALE=/tmp/homedroid-tailscale"))
        assertFalse("the server script must not start sshd itself (pgrep self-match)", withPhone[2].contains("sshd_homedroid.conf"))
        assertTrue(withPhone[2].contains("--tcp=${GentleShellCore.SSH_BRIDGE_PORT} tcp://127.0.0.1:${GentleShellCore.SSH_BRIDGE_PORT}"))
        assertTrue(withPhone[2].contains("web-prefix"))
        assertTrue(withPhone[2].contains("--https=8443 --set-path=/ \"http://127.0.0.1:47472\$P\""))
        assertTrue(withPhone[2].contains("run --web=${GentleShellCore.SERVER_PORT}"))
        assertFalse(withPhone[2].contains("--tailnet"))

        val localOnly = GentleShellCore.serverCommand(phoneAccess = false)
        assertTrue(localOnly[2].endsWith("exec \"\$bin\" run"))
        assertFalse(localOnly[2].contains("--web="))
        assertFalse(localOnly[2].contains("--https=8443"))
    }

    @Test fun sshBridgeRunsInForegroundForTheSupervisor() {
        val cmd = GentleShellCore.sshBridgeCommand()
        assertEquals("/bin/sh", cmd[0])
        assertTrue(cmd[2].endsWith("exec /usr/sbin/sshd -D -e -f /etc/ssh/sshd_homedroid.conf"))
        assertFalse(cmd[2].contains("pgrep"))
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
