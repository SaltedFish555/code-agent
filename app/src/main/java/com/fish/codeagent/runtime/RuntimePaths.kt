package com.fish.codeagent.runtime

import android.content.Context
import android.util.Log
import com.fish.codeagent.common.SafeFileIo
import java.io.File
import java.security.MessageDigest
import java.util.UUID

class RuntimePaths(
    val filesDir: File,
    val nativeLibDir: String,
) {
    private val preloadLock = Any()

    @Volatile
    private var preloadAssetProvider: (() -> ByteArray)? = null

    @Volatile
    private var preloadSynced = false

    val rootfsDir: File = File(filesDir, "rootfs")
    val partialRootfsDir: File = File(filesDir, "rootfs.partial")
    val oldRootfsDir: File = File(filesDir, "rootfs.old")
    val downloadCacheFile: File = File(filesDir, "rootfs.tar.xz.part")
    val downloadMetaFile: File = File(filesDir, "rootfs.tar.xz.part.meta")
    val prootTmpDir: File = File(filesDir, "proot-tmp")
    val fakeProcDir: File = File(filesDir, "fake-proc")
    val markerFile: File = File(filesDir, "rootfs.json")
    val workspaceDir: File = File(rootfsDir, "root/workspace")
    val sandboxDir: File = File(filesDir, "sandbox")
    val sandboxEmptyDir: File = File(sandboxDir, "empty")
    val sandboxTmpDir: File = File(sandboxDir, "tmp")
    val sandboxShmDir: File = File(sandboxDir, "shm")
    val sandboxPreloadLib: File = File(sandboxDir, "libca_sandbox.so")

    val prootExecutable: File = File(nativeLibDir, "libproot.so")
    val prootLoader: File = File(nativeLibDir, "libproot-loader.so")
    val landlockWrapperExecutable: File = File(nativeLibDir, "liblandlock_wrap.so")

    fun fakeProcEntries(): List<Pair<File, String>> = listOf(
        File(fakeProcDir, "stat") to "/proc/stat",
        File(fakeProcDir, "loadavg") to "/proc/loadavg",
        File(fakeProcDir, "uptime") to "/proc/uptime",
        File(fakeProcDir, "version") to "/proc/version",
        File(fakeProcDir, "vmstat") to "/proc/vmstat",
    )

    fun ensureSupportDirs() {
        listOf(prootTmpDir, fakeProcDir, sandboxEmptyDir, sandboxTmpDir, sandboxShmDir).forEach(File::mkdirs)
    }

    fun createInvocationSandboxDirs(): Pair<File, File> {
        ensureSupportDirs()
        val runId = "run-${UUID.randomUUID().toString().take(12)}"
        return File(sandboxTmpDir, runId).apply { mkdirs() } to File(sandboxShmDir, runId).apply { mkdirs() }
    }

    internal fun hasPreloadProvider(): Boolean = preloadAssetProvider != null

    internal fun setPreloadAssetProvider(provider: () -> ByteArray) {
        synchronized(preloadLock) {
            preloadAssetProvider = provider
            preloadSynced = false
        }
    }

    fun ensureSandboxPreloadExtracted(): Boolean {
        if (preloadSynced && sandboxPreloadLib.isFile) return true
        val provider = preloadAssetProvider ?: return sandboxPreloadLib.isFile
        return extractPreload(provider)
    }

    fun ensureSandboxPreloadExtracted(context: Context): Boolean {
        val appContext = context.applicationContext
        val assetReader: () -> ByteArray = { appContext.assets.open(SANDBOX_PRELOAD_ASSET).use { it.readBytes() } }
        if (preloadAssetProvider == null) preloadAssetProvider = assetReader
        return extractPreload(assetReader)
    }

    internal fun ensurePreloadBytesSynced(assetBytes: ByteArray) {
        synchronized(preloadLock) {
            ensurePreloadBytesSyncedLocked(assetBytes)
            preloadSynced = true
        }
    }

    private fun extractPreload(provider: () -> ByteArray): Boolean = synchronized(preloadLock) {
        if (preloadSynced && sandboxPreloadLib.isFile) return@synchronized true
        try {
            ensurePreloadBytesSyncedLocked(provider())
            preloadSynced = true
            true
        } catch (e: Exception) {
            runCatching { Log.e(TAG, "Failed to extract libca_sandbox.so from assets", e) }
            false
        }
    }

    private fun ensurePreloadBytesSyncedLocked(assetBytes: ByteArray) {
        sandboxDir.mkdirs()
        val needsWrite = !sandboxPreloadLib.isFile ||
            sandboxPreloadLib.length() != assetBytes.size.toLong() ||
            !sha256(sandboxPreloadLib.readBytes()).contentEquals(sha256(assetBytes))
        if (needsWrite) {
            SafeFileIo.writeBytesAtomically(sandboxPreloadLib, assetBytes, ownerOnly = true, preservePermissions = false)
        }
        setOwnerOnlyReadExec(sandboxPreloadLib)
    }

    private fun setOwnerOnlyReadExec(file: File) {
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setExecutable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
        file.setExecutable(true, true)
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    companion object {
        private const val TAG = "RuntimePaths"
        private const val SANDBOX_PRELOAD_ASSET = "sandbox/libca_sandbox.so"

        fun from(context: Context): RuntimePaths {
            val appContext = context.applicationContext
            return RuntimePaths(
                filesDir = appContext.filesDir,
                nativeLibDir = appContext.applicationInfo.nativeLibraryDir,
            ).apply {
                setPreloadAssetProvider {
                    appContext.assets.open(SANDBOX_PRELOAD_ASSET).use { it.readBytes() }
                }
            }
        }
    }
}
