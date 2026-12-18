package dev.homedroid

import org.json.JSONObject

/**
 * Pure configuration, Tailscale route, and command helpers for the Gentle Shell module.
 * Kept free of Android imports so it can be unit-tested directly on the JVM.
 */
object GentleShellCore {
    const val APP_ID = "gentle-shell"
    const val SERVER_DAEMON = "gentle-shell-server"
    const val SERVER_TAILNET_PORT = 47471
    const val SERVER_PORT = 47472
    const val PHONE_ACCESS_HTTPS_PORT = 8443
    const val TAILSCALE_BIN_GUEST = "/usr/local/lib/homedroid/bin"
    const val TAILSCALE_DIR_GUEST = "/run/homedroid-tailscale"

    data class Settings(val serverEnabled: Boolean, val phoneAccess: Boolean)

    /**
     * Command to run the optional gentle-shell-server daemon inside Alpine.
     * Wires `GENTLE_SHELL_TAILSCALE` to Homedroid's tailscaled socket so both `--tailnet`
     * remote access (port 47471) and `--web=47472` phone access resolve this phone's tailnet host.
     */
    fun serverCommand(phoneAccess: Boolean = false): List<String> {
        val flags = if (phoneAccess) "--tailnet --web=$SERVER_PORT" else "--tailnet"
        return listOf(
            "/bin/sh",
            "-ec",
            "mkdir -p /root/.gentle-shell /root/.local/state /tmp\n" +
                "bin=/usr/local/bin/gentle-shell-server\n" +
                "[ -x \"\$bin\" ] || bin=/root/.local/bin/gentle-shell-server\n" +
                "[ -x \"\$bin\" ] || { echo 'Missing gentle-shell-server binary: reinstall the module'; exit 1; }\n" +
                "ts_bin=$TAILSCALE_BIN_GUEST/tailscale\n" +
                "ts_sock=$TAILSCALE_DIR_GUEST/tailscaled.sock\n" +
                "if [ -x \"\$ts_bin\" ]; then\n" +
                "  i=0; while [ ! -S \"\$ts_sock\" ] && [ \"\$i\" -lt 30 ]; do sleep 0.5; i=\$((i + 1)); done\n" +
                "  cat > /tmp/homedroid-tailscale <<'TS'\n" +
                "#!/bin/sh\n" +
                "exec $TAILSCALE_BIN_GUEST/tailscale --socket=$TAILSCALE_DIR_GUEST/tailscaled.sock \"\$@\"\n" +
                "TS\n" +
                "  chmod 755 /tmp/homedroid-tailscale\n" +
                "  export GENTLE_SHELL_TAILSCALE=/tmp/homedroid-tailscale\n" +
                "fi\n" +
                "exec \"\$bin\" run $flags",
        )
    }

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
     * Adds or removes the Tailscale Serve route `https:8443 -> 127.0.0.1:47472` for
     * `gentle-shell-server` inside `Config.tailscaleAppRoutes`, preserving all other routes.
     */
    fun syncTailscaleRoute(existingRoutesJson: String, enablePhoneAccessRoute: Boolean): String {
        val kept = TailscaleServeCore.parseRoutes(existingRoutesJson)
            .filterNot { it.app == SERVER_DAEMON }
        val updated = if (enablePhoneAccessRoute) {
            kept + TailscaleServeCore.Route(
                app = SERVER_DAEMON,
                mode = "tailnet",
                port = SERVER_PORT,
                listen = PHONE_ACCESS_HTTPS_PORT,
            )
        } else {
            kept
        }
        return TailscaleServeCore.routesJson(updated.sortedBy { it.app })
    }
}
