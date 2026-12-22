package dev.homedroid

import org.json.JSONObject

/**
 * Pure configuration, Tailscale route, and command helpers for the Gentle Shell module.
 * Kept free of Android imports so it can be unit-tested directly on the JVM.
 */
object GentleShellCore {
    const val APP_ID = "gentle-shell"
    const val ENGRAM_APP_ID = "gentle-engram"
    const val SERVER_DAEMON = "gentle-shell-server"
    const val SSH_DAEMON = "gentle-shell-ssh"
    const val SERVER_TAILNET_PORT = 47471
    const val SERVER_PORT = 47472
    const val PHONE_ACCESS_HTTPS_PORT = 8443
    const val SSH_BRIDGE_PORT = 2222
    const val AUTHORIZED_KEYS_GUEST = "/etc/ssh/authorized_keys_homedroid"
    const val TAILSCALE_BIN_GUEST = "/usr/local/lib/homedroid/bin"
    const val TAILSCALE_DIR_GUEST = "/run/homedroid-tailscale"

    data class Settings(val serverEnabled: Boolean, val phoneAccess: Boolean)

    /**
     * Generates the sshd config for the loopback Gentle Desktop SSH bridge (`:2222`).
     * Reads Homedroid's bound authorized keys file first, then Alpine's own root key files.
     */
    fun sshdConfig(): String = """
        Port $SSH_BRIDGE_PORT
        ListenAddress 127.0.0.1
        HostKey /etc/ssh/ssh_host_ed25519_key
        AuthorizedKeysFile $AUTHORIZED_KEYS_GUEST /etc/ssh/authorized_keys_root .ssh/authorized_keys
        PasswordAuthentication no
        KbdInteractiveAuthentication no
        PermitRootLogin prohibit-password
        StrictModes no
        AllowTcpForwarding yes
        UseDNS no
        SetEnv PATH=/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin HOME=/root SHELL=/bin/bash GENTLE_SHELL_TAILSCALE=/tmp/homedroid-tailscale
        PidFile /tmp/sshd.pid
    """.trimIndent()

    /** Ready-to-paste SSH URI for Gentle Desktop, or null when Tailscale has no MagicDNS host yet. */
    fun sshTarget(tailscaleDns: String?): String? {
        val host = tailscaleDns?.trim()?.trimEnd('.').orEmpty()
        return if (host.isEmpty()) null else "ssh://root@$host:$SSH_BRIDGE_PORT"
    }

    /** HTTPS URL for optional Phone access (`:8443`), or null when Tailscale has no MagicDNS host yet. */
    fun phoneAccessUrl(tailscaleDns: String?): String? {
        val host = tailscaleDns?.trim()?.trimEnd('.').orEmpty()
        return if (host.isEmpty()) null else "https://$host:$PHONE_ACCESS_HTTPS_PORT"
    }

    /** Returns true when an authorized_keys file contains at least one non-empty, non-comment line. */
    fun hasAuthorizedKeys(content: String?): Boolean =
        content?.lineSequence()?.any {
            val t = it.trim()
            t.isNotEmpty() && !t.startsWith("#")
        } == true

    /**
     * Returns the first trimmed non-empty line if it starts with a supported OpenSSH public key
     * prefix (`ssh-ed25519 `, `ssh-rsa `, or `ecdsa-sha2-`), or null otherwise.
     */
    fun parsePublicKey(raw: String?): String? {
        val line = raw?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() } ?: return null
        return if (
            line.startsWith("ssh-ed25519 ") ||
            line.startsWith("ssh-rsa ") ||
            line.startsWith("ecdsa-sha2-")
        ) line else null
    }

    private fun tailscaleWrapperSnippet(): String =
        "  cat > /tmp/homedroid-tailscale <<'TS'\n" +
            "#!/bin/sh\n" +
            "exec $TAILSCALE_BIN_GUEST/tailscale --socket=$TAILSCALE_DIR_GUEST/tailscaled.sock \"\$@\"\n" +
            "TS\n" +
            "  chmod 755 /tmp/homedroid-tailscale\n"

    /**
     * Command to run the optional gentle-shell-server daemon inside Alpine.
     * Wires `GENTLE_SHELL_TAILSCALE` to Homedroid's tailscaled socket so both `--tailnet`
     * remote access (port 47471) and `--web=47472` phone access resolve this phone's tailnet host.
     * When [phoneAccess] is true, also keeps watching `/root/.local/state/gentle-shell-server/web-prefix`
     * for the lifetime of the server and maps Tailscale Serve HTTPS `:8443` (`/` and `$P`) to
     * `http://127.0.0.1:47472$P`.
     */
    fun serverCommand(phoneAccess: Boolean = false): List<String> {
        // Android userspace-networking tailscaled cannot bind 100.x.y.z directly (os error 99),
        // so gentle-shell-server listens on loopback (--web=47472) or its local socket (run).
        val flags = if (phoneAccess) "--web=$SERVER_PORT" else ""
        val runLine = if (flags.isEmpty()) "exec \"\$bin\" run" else "exec \"\$bin\" run $flags"
        val mapPhoneRoute = if (phoneAccess) {
            "  (\n" +
                "    parent=\$\$\n" +
                "    last_prefix=\"\"\n" +
                "    while kill -0 \"\$parent\" 2>/dev/null; do\n" +
                "      if [ -s /root/.local/state/gentle-shell-server/web-prefix ]; then\n" +
                "        prefix=\$(cat /root/.local/state/gentle-shell-server/web-prefix 2>/dev/null | tr -d '\\r\\n')\n" +
                "        if [ -n \"\$prefix\" ] && [ \"\$prefix\" != \"\$last_prefix\" ]; then\n" +
                "          P=\"/\${prefix#/}\"\n" +
                "          if /tmp/homedroid-tailscale serve --bg --https=$PHONE_ACCESS_HTTPS_PORT --set-path=\"\$P\" \"http://127.0.0.1:$SERVER_PORT\$P\" >/dev/null 2>&1 && \\\n" +
                "             /tmp/homedroid-tailscale serve --bg --https=$PHONE_ACCESS_HTTPS_PORT --set-path=/ \"http://127.0.0.1:$SERVER_PORT\$P\" >/dev/null 2>&1; then\n" +
                "            last_prefix=\"\$prefix\"\n" +
                "          fi\n" +
                "        fi\n" +
                "        sleep 15\n" +
                "      else\n" +
                "        sleep 2\n" +
                "      fi\n" +
                "    done\n" +
                "  ) &\n"
        } else {
            ""
        }
        return listOf(
            "/bin/sh",
            "-ec",
            "mkdir -p /root/.gentle-shell /root/.local/state /root/.ssh /tmp\n" +
                "chmod 700 /root/.ssh\n" +
                "if [ ! -f /root/.ssh/id_ed25519 ] && command -v ssh-keygen >/dev/null 2>&1; then\n" +
                "  ssh-keygen -t ed25519 -N \"\" -f /root/.ssh/id_ed25519 -C \"homedroid-gentle-shell\" >/dev/null 2>&1 || true\n" +
                "fi\n" +
                "bin=/usr/local/bin/gentle-shell-server\n" +
                "[ -x \"\$bin\" ] || bin=/root/.local/bin/gentle-shell-server\n" +
                "[ -x \"\$bin\" ] || { echo 'Missing gentle-shell-server binary: reinstall the module'; exit 1; }\n" +
                "ts_bin=$TAILSCALE_BIN_GUEST/tailscale\n" +
                "ts_sock=$TAILSCALE_DIR_GUEST/tailscaled.sock\n" +
                "if [ -x \"\$ts_bin\" ]; then\n" +
                "  i=0; while [ ! -S \"\$ts_sock\" ] && [ \"\$i\" -lt 75 ]; do sleep 0.2; i=\$((i + 1)); done\n" +
                tailscaleWrapperSnippet() +
                "  export GENTLE_SHELL_TAILSCALE=/tmp/homedroid-tailscale\n" +
                "  /tmp/homedroid-tailscale serve --bg --tcp=$SSH_BRIDGE_PORT tcp://127.0.0.1:$SSH_BRIDGE_PORT >/dev/null 2>&1 || true\n" +
                mapPhoneRoute +
                "fi\n" +
                runLine,
        )
    }

    /**
     * The Desktop SSH bridge (loopback :2222) as its own supervised daemon, in the foreground (-D)
     * so the Supervisor restarts it if it dies. Tailscale Serve publishes it on the tailnet.
     * Rewrites `/etc/ssh/sshd_homedroid.conf` on every start so existing installs are upgraded automatically.
     * Also writes `/tmp/homedroid-tailscale` so SSH-invoked `gentle-shell-server stdio` can reach tailscaled.
     */
    fun sshBridgeCommand(): List<String> = listOf(
        "/bin/sh",
        "-ec",
        "mkdir -p /run/sshd /etc/ssh /tmp\n" +
            "[ -x /usr/sbin/sshd ] || { echo 'Missing sshd: reinstall the Gentle Shell module'; exit 1; }\n" +
            "[ -f /etc/ssh/ssh_host_ed25519_key ] || ssh-keygen -A >/dev/null 2>&1 || true\n" +
            "if [ -x \"$TAILSCALE_BIN_GUEST/tailscale\" ]; then\n" +
            tailscaleWrapperSnippet() +
            "fi\n" +
            "cat > /etc/ssh/sshd_homedroid.conf <<'SSHCONF'\n" +
            sshdConfig() + "\n" +
            "SSHCONF\n" +
            "rm -f /tmp/sshd.pid\n" +
            "exec /usr/sbin/sshd -D -e -f /etc/ssh/sshd_homedroid.conf",
    )

    /**
     * Parses the JSON body of `POST /api/modules/gentle-shell/server`.
     * Requires boolean `serverEnabled`; optional boolean `phoneAccess` defaults to [currentPhoneAccess].
     */
    fun parseSettings(body: String, currentPhoneAccess: Boolean = false): Settings {
        val json = try {
            JSONObject(body)
        } catch (_: Exception) {
            throw IllegalArgumentException("Expected a JSON object")
        }
        val rawServer = json.opt("serverEnabled")
        if (rawServer !is Boolean) {
            throw IllegalArgumentException("serverEnabled must be true or false")
        }
        val phoneAccess = if (json.has("phoneAccess")) {
            val rawPhone = json.opt("phoneAccess")
            if (rawPhone !is Boolean) throw IllegalArgumentException("phoneAccess must be true or false")
            rawPhone
        } else {
            currentPhoneAccess
        }
        return Settings(serverEnabled = rawServer, phoneAccess = phoneAccess)
    }

    /**
     * Removes any generic `gentle-shell-server` entry from `Config.tailscaleAppRoutes` so
     * `TailscaleServeCore` does not clobber the secret-path `:8443` Serve route mapped by
     * [serverCommand], while preserving all other app routes.
     */
    fun stripGenericTailscaleRoute(existingRoutesJson: String): String {
        val kept = TailscaleServeCore.parseRoutes(existingRoutesJson)
            .filterNot { it.app == SERVER_DAEMON }
        return TailscaleServeCore.routesJson(kept.sortedBy { it.app })
    }

    /**
     * One-time upgrade migration for existing Gentle Shell installs from before Engram was split
     * into its own standalone `gentle-engram` module: mark `gentle-engram` installed once when
     * `gentle-shell` is already installed and `/usr/local/bin/engram` is present on disk, so
     * existing phones keep serving Engram without data loss while still allowing later uninstall.
     */
    fun shouldMigrateEngram(
        sentinelExists: Boolean,
        gentleShellInstalled: Boolean,
        gentleEngramInstalled: Boolean,
        engramBinaryExists: Boolean,
    ): Boolean = !sentinelExists && gentleShellInstalled && !gentleEngramInstalled && engramBinaryExists
}
