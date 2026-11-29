package com.andysu.host

import java.io.File
import java.net.URL

/**
 * Channel credential (Host API level 5) for releases on private hosting, e.g. a private GitHub
 * branch read through raw.githubusercontent.com. Stored in `<root>/auth_token`, which lives in
 * the app's no-backup files dir, and sent only over HTTPS to the host of `manifest_url`, so a
 * download URL on another host never sees it.
 */
internal object Auth {
    private const val FILE = "auth_token"

    fun get(root: File): String? =
        runCatching { File(root, FILE).readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    fun set(root: File, token: String?) {
        val t = token?.trim().orEmpty()
        require(t.none { it == '\r' || it == '\n' }) { "token must be a single line" }
        if (t.isEmpty()) File(root, FILE).delete() else UpdateMode.write(root, FILE, t)
    }

    /** The Authorization value for [url], or null when it must not carry the token. Pure. */
    fun headerFor(url: String, manifestUrl: String, token: String?): String? {
        if (token.isNullOrEmpty()) return null
        val target = runCatching { URL(url) }.getOrNull() ?: return null
        val channel = runCatching { URL(manifestUrl) }.getOrNull() ?: return null
        if (!target.protocol.equals("https", ignoreCase = true)) return null
        if (!target.host.equals(channel.host, ignoreCase = true)) return null
        return "Bearer $token"
    }

    /** Header for a request made by this host process (null before AndySU is initialised). */
    fun headerFor(url: String): String? = runCatching {
        headerFor(url, AndySU.config.manifestUrl, get(AndySU.root))
    }.getOrNull()
}
