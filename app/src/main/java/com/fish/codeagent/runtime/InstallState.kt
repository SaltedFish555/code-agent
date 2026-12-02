package com.fish.codeagent.runtime

sealed interface InstallState {
    data object NotInstalled : InstallState
    data class Downloading(
        val bytesRead: Long,
        val totalBytes: Long,
    ) : InstallState {
        val progress: Float?
            get() = if (totalBytes > 0L) (bytesRead.toFloat() / totalBytes).coerceIn(0f, 1f) else null
    }

    data object Verifying : InstallState
    data class Extracting(
        val entriesExtracted: Int,
        val bytesRead: Long,
        val totalBytes: Long,
    ) : InstallState {
        val progress: Float?
            get() = if (totalBytes > 0L) (bytesRead.toFloat() / totalBytes).coerceIn(0f, 1f) else null
    }

    data object Configuring : InstallState
    data class Ready(val metadata: RootfsMetadata) : InstallState
    data class Failed(val message: String) : InstallState
}
