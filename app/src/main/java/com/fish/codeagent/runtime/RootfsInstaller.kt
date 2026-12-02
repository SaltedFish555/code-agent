package com.fish.codeagent.runtime

import com.fish.codeagent.common.NetworkSafety
import com.fish.codeagent.common.SafeFileIo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

class RootfsInstaller(
    private val paths: RuntimePaths,
    private val httpClient: OkHttpClient,
    private val extractor: TarExtractor = TarExtractor(),
    eagerReadState: Boolean = true,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }
    private val mutex = Mutex()
    private val _state = MutableStateFlow<InstallState>(
        if (eagerReadState) readInitialState() else InstallState.NotInstalled,
    )
    val state: StateFlow<InstallState> = _state.asStateFlow()

    fun refreshStatus() {
        if (!mutex.tryLock()) return
        try {
            _state.value = readInitialState()
        } finally {
            mutex.unlock()
        }
    }

    suspend fun refreshStatusAsync() = withContext(Dispatchers.IO) { refreshStatus() }

    suspend fun installFromUrl(
        url: String = RootfsSource.DEFAULT_URL,
        expectedSha256: String? = if (url == RootfsSource.DEFAULT_URL) RootfsSource.DEFAULT_SHA256 else null,
        mirror: AptMirror = AptMirror.USTC,
    ) = runInstall("安装失败") {
        paths.ensureSupportDirs()
        downloadWithResume(url, paths.downloadCacheFile)
        currentCoroutineContext().ensureActive()

        _state.value = InstallState.Verifying
        val actualSha = computeSha256(paths.downloadCacheFile)
        if (!expectedSha256.isNullOrBlank() && !actualSha.equals(expectedSha256, ignoreCase = true)) {
            clearDownloadCache()
            throw IOException("SHA256 校验失败：期望 $expectedSha256，实际 $actualSha")
        }

        extractAndFinalize(
            streamProvider = { paths.downloadCacheFile.inputStream() },
            totalBytes = paths.downloadCacheFile.length(),
            version = if (url == RootfsSource.DEFAULT_URL) RootfsSource.DEFAULT_VERSION else "custom-url",
            sourceUrl = url,
            sha256 = actualSha,
            mirror = mirror,
        )
        clearDownloadCache()
    }

    suspend fun installFromLocalStream(
        streamProvider: () -> InputStream,
        displayName: String,
        totalBytes: Long = -1L,
        mirror: AptMirror = AptMirror.USTC,
    ) = runInstall("本地导入失败") {
        paths.ensureSupportDirs()
        extractAndFinalize(
            streamProvider = streamProvider,
            totalBytes = totalBytes,
            version = "local:$displayName",
            sourceUrl = "local://$displayName",
            sha256 = "",
            mirror = mirror,
        )
    }

    suspend fun updateMirror(mirror: AptMirror) = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (!paths.rootfsDir.exists()) return@withContext
            RootfsConfigurator.writeAptSources(paths.rootfsDir, mirror)
            val current = (state.value as? InstallState.Ready)?.metadata ?: return@withContext
            val updated = current.copy(mirrorId = mirror.id)
            writeMarkerAtomically(updated)
            _state.value = InstallState.Ready(updated)
        }
    }

    suspend fun reset() = mutex.withLock {
        withContext(Dispatchers.IO) {
            paths.markerFile.delete()
            clearDownloadCache()
            listOf(
                paths.partialRootfsDir, paths.oldRootfsDir, paths.rootfsDir,
                paths.prootTmpDir, paths.sandboxTmpDir, paths.sandboxShmDir, paths.fakeProcDir,
            ).forEach(RuntimeCleaner::deleteTreeNoFollow)
            _state.value = InstallState.NotInstalled
        }
    }

    suspend fun computeDiskUsageBytes(): Long = withContext(Dispatchers.IO) {
        RuntimeCleaner.computeDirectorySizeNoFollow(paths.rootfsDir)
    }

    private suspend fun runInstall(defaultError: String, block: suspend () -> Unit) = mutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                block()
            } catch (e: CancellationException) {
                RuntimeCleaner.deleteTreeNoFollow(paths.partialRootfsDir)
                _state.value = readInitialState()
                throw e
            } catch (e: Exception) {
                RuntimeCleaner.deleteTreeNoFollow(paths.partialRootfsDir)
                _state.value = InstallState.Failed(e.message ?: defaultError)
            }
        }
    }

    private suspend fun extractAndFinalize(
        streamProvider: () -> InputStream,
        totalBytes: Long,
        version: String,
        sourceUrl: String,
        sha256: String,
        mirror: AptMirror,
    ) {
        val ctx = currentCoroutineContext()
        ctx.ensureActive()
        RuntimeCleaner.deleteTreeNoFollow(paths.partialRootfsDir)
        // Recover workspaces from any stranded oldRootfsDir left by an interrupted prior swap.
        var strandedOldWorkspaces = false
        if (paths.oldRootfsDir.exists()) {
            if (paths.rootfsDir.exists()) {
                if (preserveUserWorkspaces(paths.oldRootfsDir, paths.rootfsDir)) {
                    RuntimeCleaner.deleteTreeNoFollow(paths.oldRootfsDir)
                } else {
                    strandedOldWorkspaces = true
                }
            } else {
                strandedOldWorkspaces = true
            }
        }
        paths.partialRootfsDir.mkdirs()

        _state.value = InstallState.Extracting(0, 0L, totalBytes)
        streamProvider().use { input ->
            extractor.extract(
                rawStream = input,
                destDir = paths.partialRootfsDir,
                totalCompressedBytes = totalBytes,
                isCancelled = { !ctx.isActive || Thread.currentThread().isInterrupted },
            ) { entries, read, total ->
                _state.value = InstallState.Extracting(entries, read, total)
            }
        }
        ctx.ensureActive()

        _state.value = InstallState.Configuring
        RootfsConfigurator.configure(paths.partialRootfsDir, paths.fakeProcDir, mirror)
        ctx.ensureActive()

        val hadExistingRootfs = paths.rootfsDir.exists()
        var preservedAllWorkspaces = true
        if (hadExistingRootfs) {
            if (strandedOldWorkspaces) {
                preservedAllWorkspaces = preserveUserWorkspaces(paths.oldRootfsDir, paths.partialRootfsDir)
                if (preservedAllWorkspaces) {
                    RuntimeCleaner.deleteTreeNoFollow(paths.oldRootfsDir)
                } else {
                    throw IOException("无法安全迁移上次中断遗留的工作区目录，已中止覆盖以防数据丢失")
                }
            }
            if (!paths.rootfsDir.renameTo(paths.oldRootfsDir)) {
                throw IOException("无法暂存旧 rootfs 目录，已保留原环境")
            }
            if (!paths.partialRootfsDir.renameTo(paths.rootfsDir)) {
                paths.oldRootfsDir.renameTo(paths.rootfsDir)
                throw IOException("无法原子切换到 rootfs 目录，已回滚原环境")
            }
            preservedAllWorkspaces = preserveUserWorkspaces(paths.oldRootfsDir, paths.rootfsDir)
        } else {
            if (!paths.partialRootfsDir.renameTo(paths.rootfsDir)) {
                throw IOException("无法原子切换到 rootfs 目录")
            }
            if (strandedOldWorkspaces && paths.oldRootfsDir.exists()) {
                preservedAllWorkspaces = preserveUserWorkspaces(paths.oldRootfsDir, paths.rootfsDir)
            }
        }

        val metadata = RootfsMetadata(
            version = version,
            sourceUrl = sourceUrl,
            sha256 = sha256,
            mirrorId = mirror.id,
            installedAtEpochMs = System.currentTimeMillis(),
        )
        writeMarkerAtomically(metadata)
        _state.value = InstallState.Ready(metadata)

        if ((hadExistingRootfs || strandedOldWorkspaces) && preservedAllWorkspaces && paths.oldRootfsDir.exists()) {
            runCatching { RuntimeCleaner.deleteTreeNoFollow(paths.oldRootfsDir) }
        }
    }

    private fun preserveUserWorkspaces(oldRootfs: File, newRootfs: File): Boolean {
        val oldWsRoot = File(oldRootfs, "root/workspace")
        if (!Files.isDirectory(oldWsRoot.toPath(), LinkOption.NOFOLLOW_LINKS)) return true
        val newWsRoot = File(newRootfs, "root/workspace")
        if (Files.isSymbolicLink(newWsRoot.toPath())) return false
        newWsRoot.mkdirs()
        if (!Files.isDirectory(newWsRoot.toPath(), LinkOption.NOFOLLOW_LINKS)) return false

        val entries = oldWsRoot.listFiles() ?: return false
        var allPreserved = true
        for (child in entries) {
            val dest = File(newWsRoot, child.name)
            val destPath = dest.toPath()
            if (Files.exists(destPath, LinkOption.NOFOLLOW_LINKS)) {
                val destIsEmptyDir = Files.isDirectory(destPath, LinkOption.NOFOLLOW_LINKS) &&
                    dest.listFiles()?.isEmpty() == true
                if (destIsEmptyDir) {
                    runCatching { Files.delete(destPath) }
                } else {
                    val backupDest = uniquePreservedFile(newWsRoot, "${child.name}.rootfs-default")
                    if (!dest.renameTo(backupDest)) {
                        val altTarget = uniquePreservedFile(newWsRoot, "${child.name}.preserved")
                        if (!moveEntrySafely(child, altTarget)) allPreserved = false
                        continue
                    }
                }
            }
            if (!moveEntrySafely(child, dest)) allPreserved = false
        }
        return allPreserved
    }

    private fun moveEntrySafely(src: File, dst: File): Boolean {
        if (Files.exists(dst.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        if (src.renameTo(dst)) return true
        return runCatching {
            Files.move(src.toPath(), dst.toPath())
            true
        }.getOrDefault(false)
    }

    private fun uniquePreservedFile(parent: File, baseName: String): File {
        var candidate = File(parent, baseName)
        var suffix = 2
        while (Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            candidate = File(parent, "${baseName}_$suffix")
            suffix++
        }
        return candidate
    }

    private suspend fun downloadWithResume(url: String, target: File, allowRetryFresh: Boolean = true) {
        target.parentFile?.mkdirs()
        val cachedUrl = runCatching {
            if (paths.downloadMetaFile.isFile) paths.downloadMetaFile.readText(Charsets.UTF_8).trim() else null
        }.getOrNull()
        if (target.exists() && cachedUrl != url) clearDownloadCache()

        var existingBytes = if (target.exists()) target.length() else 0L
        paths.downloadMetaFile.writeText(url, Charsets.UTF_8)

        val reqBuilder = Request.Builder().url(url).apply {
            if (existingBytes > 0L) header("Range", "bytes=$existingBytes-")
        }
        val call = httpClient.newCall(reqBuilder.build())
        val shouldRetryFresh = NetworkSafety.withImmediateCancellation(onCancel = { call.cancel() }) {
            val ctx = currentCoroutineContext()
            call.execute().use { response ->
                if (response.code == 416) {
                    if (allowRetryFresh) return@use true
                    clearDownloadCache()
                    throw IOException("下载范围无效（HTTP 416）")
                }
                if (!response.isSuccessful && response.code != 206) {
                    throw IOException("下载失败（HTTP ${response.code}）")
                }
                val append = if (response.code == 206) {
                    val contentRange = response.header("Content-Range").orEmpty().trim()
                    when {
                        contentRange.startsWith("bytes $existingBytes-", ignoreCase = true) -> true
                        allowRetryFresh -> return@use true
                        else -> {
                            clearDownloadCache()
                            throw IOException("服务器返回的 Content-Range 与续传偏移不匹配：$contentRange")
                        }
                    }
                } else {
                    false
                }
                if (!append) existingBytes = 0L

                val body = response.body
                val contentLength = body.contentLength()
                val totalBytes = if (contentLength > 0L) existingBytes + contentLength else -1L
                var downloaded = existingBytes
                _state.value = InstallState.Downloading(downloaded, totalBytes)

                body.byteStream().use { input ->
                    FileOutputStream(target, append).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var lastEmit = 0L
                        while (true) {
                            ctx.ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 120L) {
                                _state.value = InstallState.Downloading(downloaded, totalBytes)
                                lastEmit = now
                            }
                        }
                        _state.value = InstallState.Downloading(downloaded, totalBytes)
                    }
                }
                false
            }
        }
        if (shouldRetryFresh) {
            clearDownloadCache()
            downloadWithResume(url, target, allowRetryFresh = false)
        }
    }

    private suspend fun computeSha256(file: File): String {
        val ctx = currentCoroutineContext()
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                ctx.ensureActive()
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun writeMarkerAtomically(metadata: RootfsMetadata) {
        SafeFileIo.writeTextAtomically(paths.markerFile, json.encodeToString(metadata), preservePermissions = false)
    }

    private fun clearDownloadCache() {
        paths.downloadCacheFile.delete()
        paths.downloadMetaFile.delete()
    }

    private fun readInitialState(): InstallState {
        if (!paths.markerFile.exists() || !paths.rootfsDir.exists()) return InstallState.NotInstalled
        return runCatching {
            InstallState.Ready(json.decodeFromString<RootfsMetadata>(paths.markerFile.readText()))
        }.getOrElse { InstallState.NotInstalled }
    }
}
