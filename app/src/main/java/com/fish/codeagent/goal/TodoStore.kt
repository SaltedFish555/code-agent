package com.fish.codeagent.goal

import com.fish.codeagent.common.SafeFileIo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.File

/**
 * Thread-safe per-conversation store for structured task checklists (`todo_write`)
 * and autonomous `/goal` loop metadata. Persists JSON files under `filesDir/goals/todos_<convId>.json`.
 *
 * Disk hydration runs asynchronously on [Dispatchers.IO] so constructing [TodoStore] on the
 * Android Main thread never performs blocking disk I/O.
 */
class TodoStore private constructor(
    filesDir: File,
    private val preloadScope: CoroutineScope,
    private val ownsScope: Boolean,
) : Closeable {
    constructor(
        filesDir: File,
        preloadScope: CoroutineScope? = null,
    ) : this(
        filesDir = filesDir,
        preloadScope = preloadScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO),
        ownsScope = preloadScope == null,
    )

    private val rootDir = File(filesDir, "goals")
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }
    private val mutex = Mutex()
    @Volatile private var diskLoaded = false

    private val _todos = MutableStateFlow<Map<Long, List<TodoItem>>>(emptyMap())
    val todos: StateFlow<Map<Long, List<TodoItem>>> = _todos.asStateFlow()

    private val _goals = MutableStateFlow<Map<Long, GoalState>>(emptyMap())
    val goals: StateFlow<Map<Long, GoalState>> = _goals.asStateFlow()

    init {
        preloadScope.launch(Dispatchers.IO) { preload() }
    }

    override fun close() {
        if (ownsScope) preloadScope.cancel()
    }

    suspend fun preload() = mutex.withLock {
        withContext(Dispatchers.IO) { ensureLoadedLocked() }
    }

    fun getTodos(conversationId: Long): List<TodoItem> = _todos.value[conversationId].orEmpty()

    fun getGoalState(conversationId: Long): GoalState? = _goals.value[conversationId]

    suspend fun refreshConversation(conversationId: Long) = mutex.withLock {
        withContext(Dispatchers.IO) {
            ensureLoadedLocked()
            applyRecordToState(conversationId, readRecord(conversationId))
        }
    }

    suspend fun updateTodos(conversationId: Long, items: List<TodoItem>): List<TodoItem> =
        mutateRecord(conversationId) { existing -> existing.copy(todos = items) to items }

    suspend fun startGoal(
        conversationId: Long,
        objective: String,
        maxAuditRounds: Int = GoalState.DEFAULT_MAX_AUDIT_ROUNDS,
    ): GoalState = mutateRecord(conversationId) { existing ->
        val goal = GoalState(
            active = true,
            objective = objective.trim(),
            currentAuditRound = 1,
            maxAuditRounds = maxAuditRounds.coerceIn(1, GoalState.MAX_AUDIT_ROUNDS_CAP),
            completed = false,
        )
        existing.copy(goal = goal) to goal
    }

    suspend fun advanceGoalRound(conversationId: Long): GoalState? = mutateRecord(conversationId) { existing ->
        val current = existing.goal
        if (!current.active) return@mutateRecord null to null
        val nextGoal = current.copy(currentAuditRound = (current.currentAuditRound + 1).coerceAtMost(current.maxAuditRounds))
        existing.copy(goal = nextGoal) to nextGoal
    }

    suspend fun finishGoal(conversationId: Long, completed: Boolean = true): GoalState? = mutateRecord(conversationId) { existing ->
        if (!existing.goal.hasHistory) return@mutateRecord null to null
        val finished = existing.goal.copy(active = false, completed = completed)
        existing.copy(goal = finished) to finished
    }

    suspend fun cancelGoal(conversationId: Long): GoalState? = finishGoal(conversationId, completed = false)

    suspend fun clearConversation(conversationId: Long) = mutex.withLock {
        withContext(Dispatchers.IO) {
            ensureLoadedLocked()
            val file = fileFor(conversationId)
            if (file.exists()) file.delete()
            val tmpFile = File(rootDir, "${file.name}.tmp")
            if (tmpFile.exists()) tmpFile.delete()
            _todos.value = _todos.value - conversationId
            _goals.value = _goals.value - conversationId
        }
    }

    private suspend fun <R> mutateRecord(
        conversationId: Long,
        transform: (ConversationGoalRecord) -> Pair<ConversationGoalRecord?, R>,
    ): R = mutex.withLock {
        withContext(Dispatchers.IO) {
            ensureLoadedLocked()
            val (updated, result) = transform(readOrMemoryRecord(conversationId))
            if (updated != null) {
                persistRecord(conversationId, updated)
                applyRecordToState(conversationId, updated)
            }
            result
        }
    }

    private fun ensureLoadedLocked() {
        if (diskLoaded) return
        diskLoaded = true
        loadAllFromDisk()
    }

    private fun loadAllFromDisk() {
        if (!rootDir.isDirectory) return
        val files = rootDir.listFiles { f -> f.isFile && f.name.startsWith(FILE_PREFIX) && f.name.endsWith(FILE_SUFFIX) } ?: return
        val loadedTodos = linkedMapOf<Long, List<TodoItem>>()
        val loadedGoals = linkedMapOf<Long, GoalState>()
        for (file in files) {
            val record = SafeFileIo.safeRunCatching {
                json.decodeFromString<ConversationGoalRecord>(file.readText(Charsets.UTF_8))
            }.getOrNull() ?: continue
            if (record.todos.isNotEmpty()) loadedTodos[record.conversationId] = record.todos
            if (record.goal.hasHistory) loadedGoals[record.conversationId] = record.goal
        }
        _todos.value = loadedTodos
        _goals.value = loadedGoals
    }

    private fun readOrMemoryRecord(conversationId: Long): ConversationGoalRecord {
        val memTodos = _todos.value[conversationId]
        val memGoal = _goals.value[conversationId]
        return if (memTodos != null || memGoal != null) {
            ConversationGoalRecord(conversationId, memTodos.orEmpty(), memGoal ?: GoalState())
        } else {
            readRecord(conversationId) ?: ConversationGoalRecord(conversationId = conversationId)
        }
    }

    private fun readRecord(conversationId: Long): ConversationGoalRecord? {
        val file = fileFor(conversationId)
        if (!file.isFile) return null
        return SafeFileIo.safeRunCatching {
            json.decodeFromString<ConversationGoalRecord>(file.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    private fun persistRecord(conversationId: Long, record: ConversationGoalRecord) {
        val target = fileFor(conversationId)
        if (record.todos.isEmpty() && !record.goal.hasHistory) {
            if (target.exists()) target.delete()
            return
        }
        SafeFileIo.writeTextAtomically(target, json.encodeToString(record))
    }

    private fun applyRecordToState(conversationId: Long, record: ConversationGoalRecord?) {
        _todos.value = if (record == null || record.todos.isEmpty()) {
            _todos.value - conversationId
        } else {
            _todos.value + (conversationId to record.todos)
        }
        _goals.value = if (record == null || !record.goal.hasHistory) {
            _goals.value - conversationId
        } else {
            _goals.value + (conversationId to record.goal)
        }
    }

    private fun fileFor(conversationId: Long): File = File(rootDir, "$FILE_PREFIX$conversationId$FILE_SUFFIX")

    companion object {
        private const val FILE_PREFIX = "todos_"
        private const val FILE_SUFFIX = ".json"
    }
}
