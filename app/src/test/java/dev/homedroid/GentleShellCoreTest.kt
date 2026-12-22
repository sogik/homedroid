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
        assertTrue(withPhone[2].contains("mkdir -p /root/.gentle-shell /root/.local/state /root/.ssh /tmp"))
        assertTrue(withPhone[2].contains("chmod 700 /root/.ssh"))
        assertTrue(withPhone[2].contains("ssh-keygen -t ed25519 -N \"\" -f /root/.ssh/id_ed25519 -C \"homedroid-gentle-shell\""))
        assertTrue(withPhone[2].contains("GENTLE_SHELL_TAILSCALE=/tmp/homedroid-tailscale"))
        assertFalse("the server script must not start sshd itself (pgrep self-match)", withPhone[2].contains("sshd_homedroid.conf"))
        assertTrue(withPhone[2].contains("--tcp=${GentleShellCore.SSH_BRIDGE_PORT} tcp://127.0.0.1:${GentleShellCore.SSH_BRIDGE_PORT}"))
        assertTrue(withPhone[2].contains("web-prefix"))
        assertTrue("watcher must stay alive while parent lives", withPhone[2].contains("while kill -0 \"\$parent\" 2>/dev/null; do"))
        assertFalse("watcher must not stop after 100 iterations", withPhone[2].contains("-lt 100"))
        assertTrue(withPhone[2].contains("last_prefix"))
        assertTrue(withPhone[2].contains("--https=8443 --set-path=/ \"http://127.0.0.1:47472\$P\""))
        assertTrue(withPhone[2].contains("run --web=${GentleShellCore.SERVER_PORT}"))
        assertFalse(withPhone[2].contains("--tailnet"))

        val localOnly = GentleShellCore.serverCommand(phoneAccess = false)
        assertTrue(localOnly[2].contains("ssh-keygen -t ed25519 -N \"\" -f /root/.ssh/id_ed25519 -C \"homedroid-gentle-shell\""))
        assertTrue(localOnly[2].endsWith("exec \"\$bin\" run"))
        assertFalse(localOnly[2].contains("--web="))
        assertFalse(localOnly[2].contains("--https=8443"))
    }

    @Test fun sshdConfigBindsHomedroidKeysAndDesktopEnv() {
        val cfg = GentleShellCore.sshdConfig()
        assertTrue(cfg.contains("Port 2222"))
        assertTrue(cfg.contains("ListenAddress 127.0.0.1"))
        assertTrue(cfg.contains("HostKey /etc/ssh/ssh_host_ed25519_key"))
        assertTrue(cfg.contains("AuthorizedKeysFile ${GentleShellCore.AUTHORIZED_KEYS_GUEST} /etc/ssh/authorized_keys_root .ssh/authorized_keys"))
        assertTrue(cfg.contains("PasswordAuthentication no"))
        assertTrue(cfg.contains("KbdInteractiveAuthentication no"))
        assertTrue(cfg.contains("PermitRootLogin prohibit-password"))
        assertTrue(cfg.contains("StrictModes no"))
        assertTrue(cfg.contains("AllowTcpForwarding yes"))
        assertTrue(cfg.contains("UseDNS no"))
        assertFalse("Alpine OpenSSH logs Unsupported option GSSAPIAuthentication", cfg.contains("GSSAPIAuthentication"))
        assertTrue(cfg.contains("SetEnv PATH=/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin HOME=/root SHELL=/bin/bash GENTLE_SHELL_TAILSCALE=/tmp/homedroid-tailscale"))
        assertTrue(cfg.contains("PidFile /tmp/sshd.pid"))
    }

    @Test fun sshBridgeRunsInForegroundAndSelfHealsConfig() {
        val cmd = GentleShellCore.sshBridgeCommand()
        assertEquals("/bin/sh", cmd[0])
        assertTrue(cmd[2].contains("mkdir -p /run/sshd /etc/ssh /tmp"))
        assertTrue(cmd[2].contains("[ -f /etc/ssh/ssh_host_ed25519_key ] || ssh-keygen -A"))
        assertTrue(cmd[2].contains("if [ -x \"${GentleShellCore.TAILSCALE_BIN_GUEST}/tailscale\" ]; then"))
        assertTrue(cmd[2].contains("cat > /tmp/homedroid-tailscale <<'TS'"))
        assertTrue(cmd[2].contains("chmod 755 /tmp/homedroid-tailscale"))
        assertTrue(cmd[2].contains("cat > /etc/ssh/sshd_homedroid.conf <<'SSHCONF'"))
        assertTrue(cmd[2].contains(GentleShellCore.AUTHORIZED_KEYS_GUEST))
        assertTrue(cmd[2].contains("AllowTcpForwarding yes"))
        assertTrue(cmd[2].contains("GENTLE_SHELL_TAILSCALE=/tmp/homedroid-tailscale"))
        assertFalse(cmd[2].contains("GSSAPIAuthentication"))
        assertTrue(cmd[2].endsWith("exec /usr/sbin/sshd -D -e -f /etc/ssh/sshd_homedroid.conf"))
        assertFalse(cmd[2].contains("pgrep"))
    }

    @Test fun parsesValidOpenSshPublicKeysAndRejectsInvalidOrPrivateContent() {
        val ed = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMockKey homedroid-gentle-shell"
        val rsa = "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQMock user@host"
        val ecdsa = "ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYMock user@host"
        assertEquals(ed, GentleShellCore.parsePublicKey("\n  $ed  \nextra line"))
        assertEquals(rsa, GentleShellCore.parsePublicKey(rsa))
        assertEquals(ecdsa, GentleShellCore.parsePublicKey(ecdsa))

        assertNull(GentleShellCore.parsePublicKey(null))
        assertNull(GentleShellCore.parsePublicKey(""))
        assertNull(GentleShellCore.parsePublicKey("   \n\t  "))
        assertNull(GentleShellCore.parsePublicKey("-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC...\n"))
        assertNull(GentleShellCore.parsePublicKey("# comment line\n$ed"))
        assertNull(GentleShellCore.parsePublicKey("ssh-ed25519"))
        assertNull(GentleShellCore.parsePublicKey("not a key"))
    }

    @Test fun formatsSshTargetAndPhoneAccessUrl() {
        assertEquals("ssh://root@phone.tail1234.ts.net:2222", GentleShellCore.sshTarget("phone.tail1234.ts.net"))
        assertEquals("ssh://root@phone.tail1234.ts.net:2222", GentleShellCore.sshTarget("  phone.tail1234.ts.net.  "))
        assertNull(GentleShellCore.sshTarget(null))
        assertNull(GentleShellCore.sshTarget(""))
        assertNull(GentleShellCore.sshTarget("   "))

        assertEquals("https://phone.tail1234.ts.net:8443", GentleShellCore.phoneAccessUrl("phone.tail1234.ts.net"))
        assertEquals("https://phone.tail1234.ts.net:8443", GentleShellCore.phoneAccessUrl("phone.tail1234.ts.net."))
        assertNull(GentleShellCore.phoneAccessUrl(null))
        assertNull(GentleShellCore.phoneAccessUrl(""))
    }

    @Test fun detectsAuthorizedKeysPresence() {
        assertFalse(GentleShellCore.hasAuthorizedKeys(null))
        assertFalse(GentleShellCore.hasAuthorizedKeys(""))
        assertFalse(GentleShellCore.hasAuthorizedKeys("   \n# comment only\n\n"))
        assertTrue(GentleShellCore.hasAuthorizedKeys("# header\nssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMock user@host\n"))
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

    @Test fun migratesExistingGentleShellEngramOnceAndRespectsLaterUninstall() {
        assertTrue(
            GentleShellCore.shouldMigrateEngram(
                sentinelExists = false,
                gentleShellInstalled = true,
                gentleEngramInstalled = false,
                engramBinaryExists = true,
            ),
        )
        assertFalse(
            GentleShellCore.shouldMigrateEngram(
                sentinelExists = true,
                gentleShellInstalled = true,
                gentleEngramInstalled = false,
                engramBinaryExists = true,
            ),
        )
        assertFalse(
            GentleShellCore.shouldMigrateEngram(
                sentinelExists = false,
                gentleShellInstalled = false,
                gentleEngramInstalled = false,
                engramBinaryExists = true,
            ),
        )
        assertFalse(
            GentleShellCore.shouldMigrateEngram(
                sentinelExists = false,
                gentleShellInstalled = true,
                gentleEngramInstalled = true,
                engramBinaryExists = true,
            ),
        )
        assertFalse(
            GentleShellCore.shouldMigrateEngram(
                sentinelExists = false,
                gentleShellInstalled = true,
                gentleEngramInstalled = false,
                engramBinaryExists = false,
            ),
        )
    }
}
