package com.fish.codeagent.chat

import com.fish.codeagent.commands.CustomCommand
import com.fish.codeagent.commands.CustomCommandStore
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.skills.SkillDescriptor
import com.fish.codeagent.skills.SkillManager
import com.fish.codeagent.workspace.GitWorkspaceManager
import com.fish.codeagent.workspace.ProjectRulesLoader
import com.fish.codeagent.workspace.WorkspaceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates background loading of workspace-scoped UI signals (rules file, relative files,
 * skills, custom commands, and Git status count) with automatic cancellation & staleness guards.
 */
internal class ChatWorkspaceSignalCoordinator(
    private val workspaceManager: WorkspaceManager,
    private val gitWorkspaceManager: GitWorkspaceManager,
    private val skillManager: SkillManager? = null,
    private val customCommandStore: CustomCommandStore? = null,
) {
    private val _rulesFileName = MutableStateFlow<String?>(null)
    val rulesFileName: StateFlow<String?> = _rulesFileName.asStateFlow()

    private val _gitChanges = MutableStateFlow(0)
    val gitChanges: StateFlow<Int> = _gitChanges.asStateFlow()

    private val _workspaceFiles = MutableStateFlow<List<String>>(emptyList())
    val workspaceFiles: StateFlow<List<String>> = _workspaceFiles.asStateFlow()

    private val _invocableSkills = MutableStateFlow<List<SkillDescriptor>>(emptyList())
    val invocableSkills: StateFlow<List<SkillDescriptor>> = _invocableSkills.asStateFlow()

    private val _enabledSkillCount = MutableStateFlow(0)
    val enabledSkillCount: StateFlow<Int> = _enabledSkillCount.asStateFlow()

    private val _availableCommands = MutableStateFlow<List<CustomCommand>>(emptyList())
    val availableCommands: StateFlow<List<CustomCommand>> = _availableCommands.asStateFlow()

    private var refreshJob: Job? = null
    private var selectWorkspaceJob: Job? = null

    suspend fun selectWorkspaceOffMain(workspaceId: String) = withContext(Dispatchers.IO) {
        workspaceManager.selectWorkspace(workspaceId)
    }

    fun selectWorkspaceSerialized(
        scope: CoroutineScope,
        workspaceId: String,
        onPersistConversationWorkspace: suspend () -> Unit,
        onError: (Exception) -> Unit,
    ) {
        selectWorkspaceJob?.cancel()
        selectWorkspaceJob = scope.launch {
            SafeFileIo.safeRunCatching {
                selectWorkspaceOffMain(workspaceId)
                refresh(scope, workspaceId)
                onPersistConversationWorkspace()
            }.onFailure { err -> if (err is Exception) onError(err) }
        }
    }

    fun refresh(scope: CoroutineScope, workspaceId: String) {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            SafeFileIo.safeRunCatching {
                val (rulesFileName, files, skills, commands) = withContext(Dispatchers.IO) {
                    val hostDir = workspaceManager.hostDirFor(workspaceId)
                    WorkspaceRefreshSnapshot(
                        rulesFileName = ProjectRulesLoader.loadRules(hostDir)?.fileName,
                        files = workspaceManager.listAllRelativeFiles(workspaceId),
                        skills = skillManager?.discoverSkills(hostDir).orEmpty(),
                        commands = customCommandStore?.loadAll(hostDir).orEmpty(),
                    )
                }
                ensureActive()
                if (workspaceId != workspaceManager.activeWorkspaceId.value) return@safeRunCatching
                _rulesFileName.value = rulesFileName
                _workspaceFiles.value = files
                _invocableSkills.value = skills.filter { it.enabled && it.userInvocable }
                _enabledSkillCount.value = skills.count { it.enabled }
                _availableCommands.value = commands.filter { it.enabled }

                val gitSnap = gitWorkspaceManager.inspectStatus(workspaceId)
                ensureActive()
                if (workspaceId == workspaceManager.activeWorkspaceId.value) {
                    _gitChanges.value = if (gitSnap.isGitRepo) gitSnap.changes.size else 0
                }
            }
        }
    }

    private data class WorkspaceRefreshSnapshot(
        val rulesFileName: String?,
        val files: List<String>,
        val skills: List<SkillDescriptor>,
        val commands: List<CustomCommand>,
    )
}
