package com.fish.codeagent.chat

import android.content.Context
import android.net.Uri
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.review.CodeReviewEngine
import com.fish.codeagent.settings.AppSettings
import com.fish.codeagent.workspace.WorkspaceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates conversation lifecycle (init, switch, delete, fork), JSON/Markdown transfer,
 * pending image attachments cleanup, and ViewModel-scoped AI code review state.
 */
internal class ChatSessionCoordinator(
    private val repository: ChatRepository,
    private val settingsFlow: Flow<AppSettings>,
    private val workspaceManager: WorkspaceManager,
    private val metadataStore: ConversationMetadataStore?,
    private val signalCoordinator: ChatWorkspaceSignalCoordinator,
    private val activeId: MutableStateFlow<Long?>,
    private val onStopStreaming: () -> Unit,
    private val onToast: (String) -> Unit,
    private val onStopStreamingAndJoin: suspend (Long?) -> Unit = { onStopStreaming() },
) {
    private val _pendingAttachments = MutableStateFlow<List<String>>(emptyList())
    val pendingAttachments: StateFlow<List<String>> = _pendingAttachments.asStateFlow()
    private val attachmentLock = Any()
    private val attachmentGeneration = AtomicLong(0L)

    private val _reviewState = MutableStateFlow(CodeReviewUiState())
    val reviewState: StateFlow<CodeReviewUiState> = _reviewState.asStateFlow()
    @Volatile
    private var reviewJob: Job? = null
    private val reviewLock = Any()

    @Volatile
    private var pendingSaveJsonText: String? = null
    @Volatile
    private var activationJob: Job? = null
    private val selectionLock = Any()
    private val selectionGeneration = AtomicLong(0L)

    fun consumePendingAttachments(): List<String> = synchronized(attachmentLock) {
        attachmentGeneration.incrementAndGet()
        _pendingAttachments.value.also { _pendingAttachments.value = emptyList() }
    }

    fun restoreOrDeletePendingAttachments(scope: CoroutineScope, originConversationId: Long?, paths: List<String>) {
        if (paths.isEmpty()) return
        val toDelete = synchronized(attachmentLock) {
            if (activeId.value != originConversationId) paths
            else {
                val merged = (paths + _pendingAttachments.value).distinct()
                _pendingAttachments.value = merged.take(MAX_ATTACHMENTS)
                merged.drop(MAX_ATTACHMENTS)
            }
        }
        if (toDelete.isNotEmpty()) {
            scope.launch(Dispatchers.IO) { ImageAttachmentHelper.deleteAttachmentFiles(toDelete) }
        }
    }

    fun clearPendingAttachmentsAndDeleteFiles(scope: CoroutineScope) {
        val abandoned = consumePendingAttachments()
        if (abandoned.isNotEmpty()) {
            scope.launch(Dispatchers.IO) { ImageAttachmentHelper.deleteAttachmentFiles(abandoned) }
        }
    }

    fun addImageAttachments(scope: CoroutineScope, context: Context, uris: List<Uri>) {
        if (uris.isEmpty()) return
        val appCtx = context.applicationContext
        addImageAttachmentsWithImporter(scope, uris) { selected ->
            ImageAttachmentHelper.importFromUris(appCtx.contentResolver, appCtx.filesDir, selected)
        }
    }

    internal fun <T> addImageAttachmentsWithImporter(
        scope: CoroutineScope,
        items: List<T>,
        importer: suspend (List<T>) -> ImageImportResult,
    ) {
        if (items.isEmpty()) return
        launchSafe(scope, "图片读取失败") {
            val startGen = attachmentGeneration.get()
            val remaining = synchronized(attachmentLock) { (MAX_ATTACHMENTS - _pendingAttachments.value.size).coerceAtLeast(0) }
            if (remaining == 0) {
                onToast("单条消息最多附加 $MAX_ATTACHMENTS 张图片")
                return@launchSafe
            }
            val result = importer(items.take(remaining))
            if (result.paths.isEmpty()) {
                onToast("图片读取失败${result.lastError?.take(60)?.let { "：$it" }.orEmpty()}")
                return@launchSafe
            }
            val overflowOrStale = synchronized(attachmentLock) {
                if (attachmentGeneration.get() != startGen) result.paths
                else {
                    val slotsLeft = (MAX_ATTACHMENTS - _pendingAttachments.value.size).coerceAtLeast(0)
                    val accepted = result.paths.take(slotsLeft)
                    if (accepted.isNotEmpty()) _pendingAttachments.value = _pendingAttachments.value + accepted
                    result.paths.drop(slotsLeft)
                }
            }
            if (overflowOrStale.isNotEmpty()) {
                withContext(Dispatchers.IO) { ImageAttachmentHelper.deleteAttachmentFiles(overflowOrStale) }
            }
        }
    }

    fun removeImageAttachment(scope: CoroutineScope, path: String) {
        synchronized(attachmentLock) { _pendingAttachments.value = _pendingAttachments.value.filterNot { it == path } }
        scope.launch(Dispatchers.IO) { ImageAttachmentHelper.deleteAttachmentFiles(listOf(path)) }
    }

    fun initialize(scope: CoroutineScope) = launchSafe(scope, "初始化会话失败") {
        val startGen = selectionGeneration.get()
        metadataStore?.ensureLoaded()
        repository.recoverInterruptedStreams()
        if (selectionGeneration.get() != startGen) return@launchSafe
        val preselected = activeId.value
        if (preselected != null) {
            val existing = repository.getConversation(preselected)
            if (selectionGeneration.get() != startGen) return@launchSafe
            if (existing != null) {
                activateConversationResources(scope, startGen, preselected, existing.workspaceId)
                return@launchSafe
            }
            activeId.compareAndSet(expect = preselected, update = null)
        }
        val chosen = firstSortedConversation()
        if (selectionGeneration.get() != startGen) return@launchSafe
        val id = chosen?.id ?: repository.createConversation()
        if (selectionGeneration.get() == startGen && activeId.compareAndSet(expect = null, update = id)) {
            activateConversationResources(scope, startGen, id, chosen?.workspaceId)
        }
    }

    fun newConversation(scope: CoroutineScope, agentMode: Boolean) {
        onStopStreaming()
        clearPendingAttachmentsAndDeleteFiles(scope)
        claimSelectionTransition(scope, "创建会话失败") { gen ->
            val wsId = workspaceManager.activeWorkspaceId.value
            val id = repository.createConversation(workspaceId = wsId, agentMode = agentMode)
            if (selectionGeneration.get() != gen) return@claimSelectionTransition
            activeId.value = id
            activateConversationResources(scope, gen, id, wsId)
        }
    }

    fun selectConversation(scope: CoroutineScope, id: Long, stopActiveStream: Boolean) {
        if (activeId.value == id) return
        if (!stopActiveStream) {
            claimSelectionTransition(scope, "打开通知会话失败") { gen ->
                val target = repository.getConversation(id)
                if (selectionGeneration.get() != gen) return@claimSelectionTransition
                if (target == null) {
                    onToast("该会话已不存在")
                    if (activeId.value == null) {
                        val fallback = firstSortedConversation()
                        if (fallback != null && selectionGeneration.get() == gen &&
                            activeId.compareAndSet(expect = null, update = fallback.id)
                        ) {
                            activateConversationResources(scope, gen, fallback.id, fallback.workspaceId)
                        }
                    }
                    return@claimSelectionTransition
                }
                activeId.value = id
                activateConversationResources(scope, gen, id, target.workspaceId)
            }
            return
        }
        onStopStreaming()
        clearPendingAttachmentsAndDeleteFiles(scope)
        activeId.value = id
        claimSelectionTransition(scope, "切换会话失败") { gen -> activateConversationResources(scope, gen, id) }
    }

    fun deleteConversation(scope: CoroutineScope, id: Long) {
        if (activeId.value == id) clearPendingAttachmentsAndDeleteFiles(scope)
        launchSafe(scope, "删除会话失败") {
            onStopStreamingAndJoin(id)
            metadataStore?.removeAsync(id)
            repository.deleteConversation(id)
            if (activeId.value == id) {
                claimSelectionTransition(scope, "切换会话失败") { gen ->
                    val next = firstSortedConversation()
                    val nextId = next?.id ?: repository.createConversation()
                    if (selectionGeneration.get() != gen || activeId.value != id) return@claimSelectionTransition
                    activeId.value = nextId
                    activateConversationResources(scope, gen, nextId, next?.workspaceId)
                }
            }
        }
    }

    fun forkFromMessage(scope: CoroutineScope, convId: Long, upToMessageId: Long) =
        launchSafe(scope, "分叉会话失败") {
            val forkedId = repository.forkConversation(convId, upToMessageId)
                ?: return@launchSafe onToast("分叉会话失败")
            clearPendingAttachmentsAndDeleteFiles(scope)
            activeId.value = forkedId
            claimSelectionTransition(scope, "分叉会话失败") { gen -> activateConversationResources(scope, gen, forkedId) }
            onToast("已从该消息分叉新会话")
        }

    fun exportMarkdown(scope: CoroutineScope, id: Long, onReady: (String, String) -> Unit) =
        launchSafe(scope, "导出失败") {
            repository.exportConversationMarkdown(id).fold(
                onSuccess = { (title, markdown) -> onReady(title, markdown) },
                onFailure = { err -> onToast("导出失败：${err.message}") },
            )
        }

    suspend fun searchConversationSnippets(query: String): Map<Long, String> = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isEmpty()) return@withContext emptyMap()
        val result = LinkedHashMap<Long, String>()
        for (msg in repository.searchMessages(clean)) {
            if (!result.containsKey(msg.conversationId)) {
                SessionTransferHelper.buildSearchSnippet(msg.content, clean)
                    .takeIf { it.isNotEmpty() }?.let { result[msg.conversationId] = it }
            }
        }
        result
    }

    fun exportJson(scope: CoroutineScope, id: Long, onReady: (String, String) -> Unit) =
        launchSafe(scope, "导出 JSON 失败") {
            repository.exportConversationJson(id, pinned = metadataStore?.isPinnedAsync(id) == true).fold(
                onSuccess = { (title, jsonText) -> onReady(title, jsonText) },
                onFailure = { err -> onToast("导出 JSON 失败：${err.message}") },
            )
        }

    fun stagePendingJsonSave(jsonText: String) { pendingSaveJsonText = jsonText }
    fun clearPendingJsonSave() { pendingSaveJsonText = null }

    fun writeStagedJsonToUri(scope: CoroutineScope, context: Context, uri: Uri) {
        val payload = pendingSaveJsonText.also { pendingSaveJsonText = null }
            ?: return onToast("保存失败：导出内容已失效，请重新导出")
        val resolver = context.applicationContext.contentResolver
        launchSafe(scope, "保存失败") {
            withContext(Dispatchers.IO) {
                resolver.openOutputStream(uri)?.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                    ?: error("无法打开输出文件")
            }
            onToast("已保存会话 JSON 文件")
        }
    }

    fun importJsonFromUri(scope: CoroutineScope, context: Context, uri: Uri, onImported: (Long) -> Unit) {
        val resolver = context.applicationContext.contentResolver
        launchSafe(scope, "读取文件失败") {
            val readResult = withContext(Dispatchers.IO) {
                resolver.openInputStream(uri)?.use { SessionTransferHelper.readBoundedText(it) }
                    ?: Result.failure(IllegalStateException("无法读取所选文件"))
            }
            readResult.fold(
                onSuccess = { text -> importJson(scope, text, onImported) },
                onFailure = { err -> onToast("读取文件失败：${err.message ?: "IO 异常"}") },
            )
        }
    }

    fun importJson(scope: CoroutineScope, rawJson: String, onImported: (Long) -> Unit) =
        launchSafe(scope, "导入失败") {
            repository.importConversationJsonWithMeta(rawJson).fold(
                onSuccess = { (newId, pinned) ->
                    if (pinned) metadataStore?.setPinnedAsync(newId, true)
                    onStopStreaming()
                    clearPendingAttachmentsAndDeleteFiles(scope)
                    activeId.value = newId
                    val conv = repository.getConversation(newId)
                    claimSelectionTransition(scope, "导入失败") { gen ->
                        activateConversationResources(scope, gen, newId, conv?.workspaceId)
                    }
                    onToast("已导入会话：${conv?.title ?: ChatRepository.DEFAULT_TITLE}")
                    onImported(newId)
                },
                onFailure = { err -> onToast("导入失败：${err.message}") },
            )
        }

    fun startCodeReview(scope: CoroutineScope, engine: CodeReviewEngine?, workspaceId: String) {
        val targetEngine = engine ?: return
        val previousToCancel = synchronized(reviewLock) {
            if (_reviewState.value.isLoading && _reviewState.value.workspaceId == workspaceId && reviewJob?.isActive == true) {
                return
            }
            val prev = reviewJob
            reviewJob = null
            _reviewState.value = _reviewState.value.copy(workspaceId = workspaceId, isLoading = true, error = null)
            prev
        }
        previousToCancel?.cancel()

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                val result = targetEngine.reviewWorkspace(workspaceId, settingsFlow.first().toLlmConfig())
                synchronized(reviewLock) {
                    if (reviewJob !== self || _reviewState.value.workspaceId != workspaceId) return@synchronized
                    _reviewState.value = result.fold(
                        onSuccess = { CodeReviewUiState(workspaceId = workspaceId, report = it) },
                        onFailure = { CodeReviewUiState(workspaceId = workspaceId, error = it.message ?: "代码审查失败") },
                    )
                }
            } catch (e: CancellationException) {
                synchronized(reviewLock) {
                    if (reviewJob === self && _reviewState.value.workspaceId == workspaceId) {
                        _reviewState.value = _reviewState.value.copy(isLoading = false)
                    }
                }
                throw e
            } catch (e: Exception) {
                synchronized(reviewLock) {
                    if (reviewJob === self && _reviewState.value.workspaceId == workspaceId) {
                        _reviewState.value = CodeReviewUiState(workspaceId = workspaceId, error = e.message ?: "代码审查失败")
                    }
                }
            } finally {
                synchronized(reviewLock) { if (reviewJob === self) reviewJob = null }
            }
        }
        val started = synchronized(reviewLock) {
            if (_reviewState.value.workspaceId == workspaceId) {
                reviewJob = job
                true
            } else {
                false
            }
        }
        if (!started) {
            job.cancel()
            return
        }
        job.start()
        synchronized(reviewLock) {
            if (reviewJob === job && !job.isActive) {
                reviewJob = null
                if (_reviewState.value.workspaceId == workspaceId) {
                    _reviewState.value = _reviewState.value.copy(isLoading = false)
                }
            }
        }
    }

    fun resetReviewIfWorkspaceChanged(workspaceId: String) {
        val staleJob = synchronized(reviewLock) {
            if (_reviewState.value.workspaceId.isNotEmpty() && _reviewState.value.workspaceId != workspaceId) {
                reviewJob.also {
                    reviewJob = null
                    _reviewState.value = CodeReviewUiState(workspaceId = workspaceId)
                }
            } else null
        }
        staleJob?.cancel()
    }

    private suspend fun firstSortedConversation(): ConversationEntity? {
        val list = repository.observeConversations().first()
        return (metadataStore?.sortWithPins(list) ?: list).firstOrNull()
    }

    private fun isSelectionCurrent(gen: Long, conversationId: Long): Boolean =
        selectionGeneration.get() == gen && activeId.value == conversationId

    private fun claimSelectionTransition(scope: CoroutineScope, errorPrefix: String, block: suspend (Long) -> Unit) {
        val gen = selectionGeneration.incrementAndGet()
        synchronized(selectionLock) { activationJob.also { activationJob = null } }?.cancel()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                SafeFileIo.safeRunCatching { block(gen) }
                    .onFailure { e -> onToast("$errorPrefix：${e.message ?: e.javaClass.simpleName}") }
            } finally {
                synchronized(selectionLock) { if (activationJob === self) activationJob = null }
            }
        }
        val shouldStart = synchronized(selectionLock) {
            if (selectionGeneration.get() == gen) {
                activationJob = job
                true
            } else {
                false
            }
        }
        if (shouldStart) job.start() else job.cancel()
    }

    private suspend fun activateConversationResources(
        scope: CoroutineScope,
        gen: Long,
        conversationId: Long,
        knownWorkspaceId: String? = null,
    ) {
        if (!isSelectionCurrent(gen, conversationId)) return
        val wsId = knownWorkspaceId
            ?: repository.getConversation(conversationId)?.workspaceId
            ?: workspaceManager.activeWorkspaceId.value
        if (!isSelectionCurrent(gen, conversationId)) return
        signalCoordinator.selectWorkspaceOffMain(wsId)
        if (!isSelectionCurrent(gen, conversationId)) return
        resetReviewIfWorkspaceChanged(wsId)
        repository.refreshCheckpoints(conversationId)
        if (!isSelectionCurrent(gen, conversationId)) return
        repository.refreshGoalState(conversationId)
        if (!isSelectionCurrent(gen, conversationId)) return
        signalCoordinator.refresh(scope, wsId)
    }

    private fun launchSafe(scope: CoroutineScope, errorPrefix: String, block: suspend () -> Unit) {
        scope.launch {
            SafeFileIo.safeRunCatching { block() }
                .onFailure { e -> onToast("$errorPrefix：${e.message ?: e.javaClass.simpleName}") }
        }
    }

    companion object {
        private const val MAX_ATTACHMENTS = 3
    }
}
