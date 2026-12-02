package com.fish.codeagent.sandbox

import com.fish.codeagent.common.NetworkSafety

enum class SandboxMode(
    val id: String,
    val displayName: String,
    val shortLabel: String,
) {
    READ_ONLY("read_only", "只读沙箱", "只读"),
    WORKSPACE_WRITE("workspace_write", "工作区沙箱（推荐）", "沙箱"),
    FULL_ACCESS("full_access", "完全访问", "完全");

    companion object {
        fun fromId(id: String?): SandboxMode = entries.firstOrNull { it.id == id } ?: WORKSPACE_WRITE
    }
}

enum class SandboxNetworkMode(
    val id: String,
    val displayName: String,
    val shortLabel: String,
) {
    OFFLINE("offline", "离线模式（仅本机）", "离线"),
    ALLOWLIST_PROXY("allowlist", "白名单代理（推荐）", "白名单"),
    UNRESTRICTED("unrestricted", "允许联网", "联网");

    companion object {
        fun fromId(id: String?): SandboxNetworkMode = entries.firstOrNull { it.id == id } ?: ALLOWLIST_PROXY
    }
}

data class SandboxConfig(
    val mode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
    val networkMode: SandboxNetworkMode = SandboxNetworkMode.ALLOWLIST_PROXY,
    val allowedDomains: List<String> = DEFAULT_ALLOWED_DOMAINS,
    val protectSensitiveFiles: Boolean = true,
    val autoApproveInSandbox: Boolean = true,
) {
    fun effectiveMode(planMode: Boolean): SandboxMode =
        if (planMode) SandboxMode.READ_ONLY else mode

    fun effectiveNetworkMode(effectiveSandboxMode: SandboxMode): SandboxNetworkMode =
        if (effectiveSandboxMode == SandboxMode.FULL_ACCESS) SandboxNetworkMode.UNRESTRICTED else networkMode

    fun isDomainAllowed(rawHost: String): Boolean {
        val host = rawHost.trim().removePrefix("[").removeSuffix("]").trimEnd('.').lowercase()
        if (host.isEmpty()) return false
        if (NetworkSafety.isExplicitLoopbackHost(host)) return true
        return allowedDomains.any { matchesDomainPattern(host, it) }
    }

    companion object {
        val DEFAULT_ALLOWED_DOMAINS: List<String> = listOf(
            "pypi.org", "*.pypi.org", "files.pythonhosted.org",
            "registry.npmjs.org", "*.npmjs.org", "registry.npmmirror.com",
            "github.com", "*.github.com", "*.githubusercontent.com", "gitee.com",
            "deb.debian.org", "*.debian.org",
            "mirrors.ustc.edu.cn", "mirrors.tuna.tsinghua.edu.cn",
            "crates.io", "*.crates.io",
            "proxy.golang.org", "sum.golang.org",
            "repo1.maven.org", "dl.google.com",
        )

        fun parseDomainsText(raw: String): List<String> =
            raw.lineSequence()
                .flatMap { it.split(',').asSequence() }
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .distinct()
                .toList()

        fun formatDomainsText(domains: List<String>): String = domains.joinToString("\n")

        internal fun matchesDomainPattern(host: String, rawPattern: String): Boolean {
            val trimmed = rawPattern.trim().lowercase()
            if (trimmed.isEmpty()) return false
            if (trimmed == "*") return true
            if (trimmed.startsWith("*.")) {
                val suffix = trimmed.removePrefix("*.").trimEnd('.')
                return suffix.isNotEmpty() && !suffix.contains('*') && (host == suffix || host.endsWith(".$suffix"))
            }
            val pattern = trimmed.trimEnd('.')
            return pattern.isNotEmpty() && pattern != "*" && host == pattern
        }
    }
}
