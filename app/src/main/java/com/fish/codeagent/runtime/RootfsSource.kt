package com.fish.codeagent.runtime

import kotlinx.serialization.Serializable

enum class AptMirror(
    val id: String,
    val displayName: String,
    val debianUri: String,
    val securityUri: String,
) {
    USTC(
        id = "ustc",
        displayName = "中科大镜像 (USTC)",
        debianUri = "https://mirrors.ustc.edu.cn/debian",
        securityUri = "https://mirrors.ustc.edu.cn/debian-security",
    ),
    TUNA(
        id = "tuna",
        displayName = "清华镜像 (TUNA)",
        debianUri = "https://mirrors.tuna.tsinghua.edu.cn/debian",
        securityUri = "https://mirrors.tuna.tsinghua.edu.cn/debian-security",
    ),
    OFFICIAL(
        id = "official",
        displayName = "Debian 官方源",
        debianUri = "http://deb.debian.org/debian",
        securityUri = "http://deb.debian.org/debian-security",
    );

    companion object {
        fun fromId(id: String?): AptMirror =
            entries.firstOrNull { it.id == id } ?: USTC
    }
}

object RootfsSource {
    const val DEFAULT_DISTRO_NAME = "Debian 13 (trixie) arm64"
    const val DEFAULT_VERSION = "debian-trixie-aarch64-pd-v4.29.0"
    const val DEFAULT_URL =
        "https://github.com/termux/proot-distro/releases/download/v4.29.0/debian-trixie-aarch64-pd-v4.29.0.tar.xz"
    const val DEFAULT_SHA256 =
        "3834a11cbc6496935760bdc20cca7e2c25724d0cd8f5e4926da8fd5ca1857918"
}

@Serializable
data class RootfsMetadata(
    val version: String,
    val sourceUrl: String,
    val sha256: String,
    val mirrorId: String,
    val installedAtEpochMs: Long,
)
