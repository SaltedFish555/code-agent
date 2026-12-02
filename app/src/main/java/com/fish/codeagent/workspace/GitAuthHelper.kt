package com.fish.codeagent.workspace

import com.fish.codeagent.common.SafeFileIo
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.util.Base64
import java.util.UUID

/**
 * Shared Git HTTPS authentication & secret-redaction helpers for [WorkspaceManager] and
 * [GitWorkspaceManager]. Passes origin-scoped `http.<origin>.extraheader` via a `0600`
 * ephemeral env file sourced and immediately unlinked inside the guest shell.
 */
internal object GitAuthHelper {
    private val URL_USERINFO_REGEX = Regex("""(https?://)([^/\s@]+)@""")
    private val SAFE_REMOTE_REGEX = Regex("^[A-Za-z0-9._-]+$")

    fun extractHttpsOrigin(url: String): String? {
        val parsed = url.trim().toHttpUrlOrNull() ?: return null
        if (!parsed.scheme.equals("https", ignoreCase = true) || parsed.host.isEmpty()) return null
        val host = if (parsed.host.contains(':')) "[${parsed.host}]" else parsed.host
        return if (parsed.port == 443) "https://$host" else "https://$host:${parsed.port}"
    }

    fun isSafeRemoteName(name: String): Boolean =
        name.isNotEmpty() && !name.startsWith("-") && SAFE_REMOTE_REGEX.matches(name)

    fun encodeBasicAuth(token: String): String =
        Base64.getEncoder().encodeToString("oauth2:$token".toByteArray(Charsets.UTF_8))

    fun redactSecrets(text: String, token: String = "", basicAuth: String? = null): String {
        var masked = URL_USERINFO_REGEX.replace(text, "$1***@")
        if (token.isNotEmpty()) masked = masked.replace(token, "***")
        if (!basicAuth.isNullOrEmpty()) masked = masked.replace(basicAuth, "***")
        return masked
    }

    fun createScopedAuthEnv(rootfsDir: File, origin: String, basicAuth: String): Pair<File, String> {
        val fileName = ".ca_git_env_${UUID.randomUUID().toString().replace("-", "").take(12)}.sh"
        val hostFile = File(File(rootfsDir, "tmp").apply { mkdirs() }, fileName)
        val script = buildString {
            append("export GIT_CONFIG_COUNT=1\n")
            append("export GIT_CONFIG_KEY_0=").append(SafeFileIo.shellQuote("http.$origin.extraheader")).append('\n')
            append("export GIT_CONFIG_VALUE_0=").append(SafeFileIo.shellQuote("AUTHORIZATION: Basic $basicAuth")).append('\n')
        }
        SafeFileIo.writeOwnerOnlyText(hostFile, script)
        val quotedGuest = SafeFileIo.shellQuote("/tmp/$fileName")
        return hostFile to ". $quotedGuest && rm -f $quotedGuest && "
    }
}
