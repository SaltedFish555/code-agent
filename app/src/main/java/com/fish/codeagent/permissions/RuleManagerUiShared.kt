package com.fish.codeagent.permissions

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fish.codeagent.ui.components.ManagerAddButton
import com.fish.codeagent.ui.components.ManagerErrorBanner
import com.fish.codeagent.ui.components.ManagerItemCard
import com.fish.codeagent.ui.components.ManagerSheetTopBar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal class RuleStoreUiController<T>(
    private val coroutineScope: CoroutineScope,
    private val loadErrorLabel: String,
    private val loadRules: () -> List<T>,
    private val onChanged: () -> Unit,
) {
    var rules by mutableStateOf<List<T>>(emptyList())
        private set
    var showPresets by mutableStateOf(false)
    var statusMessage by mutableStateOf<String?>(null)
    var isErrorStatus by mutableStateOf(false)
        private set

    private var presetsAutoOpened = false
    private var reloadGeneration by mutableLongStateOf(0L)

    fun reload() {
        val gen = ++reloadGeneration
        coroutineScope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) { loadRules() }
                if (gen == reloadGeneration) {
                    rules = loaded
                    if (!presetsAutoOpened) {
                        presetsAutoOpened = true
                        if (loaded.isEmpty()) showPresets = true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                isErrorStatus = true
                statusMessage = "加载${loadErrorLabel}失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    fun <R> mutate(successMessage: (R) -> String? = { null }, block: () -> R) {
        coroutineScope.launch {
            try {
                val res = withContext(Dispatchers.IO) { block() }
                isErrorStatus = false
                successMessage(res)?.let { statusMessage = it }
                reload()
                onChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                isErrorStatus = true
                statusMessage = "操作失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }
}

@Composable
internal fun <T> rememberRuleStoreUiController(
    workspaceHostDir: File?,
    loadErrorLabel: String,
    loadRules: () -> List<T>,
    onChanged: () -> Unit,
): RuleStoreUiController<T> {
    val scope = rememberCoroutineScope()
    val latestLoad by rememberUpdatedState(loadRules)
    val latestOnChanged by rememberUpdatedState(onChanged)
    val controller = remember(workspaceHostDir) {
        RuleStoreUiController(scope, loadErrorLabel, { latestLoad() }, { latestOnChanged() })
    }
    LaunchedEffect(controller) { controller.reload() }
    return controller
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun <F> RuleManagerSheetScaffold(
    title: String,
    subtitle: String,
    hintText: String,
    filters: List<F>,
    selectedFilter: F,
    filterLabel: (F) -> String,
    onSelectFilter: (F) -> Unit,
    showPresets: Boolean,
    presetsLabel: String,
    onTogglePresets: () -> Unit,
    statusMessage: String?,
    isErrorStatus: Boolean,
    onDismissStatus: () -> Unit,
    onCreate: () -> Unit,
    onDismiss: () -> Unit,
    listContent: LazyListScope.() -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ManagerSheetTopBar(
                title = title,
                subtitle = subtitle,
                actions = { ManagerAddButton(label = "新建", onClick = onCreate) },
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                filters.forEach { item ->
                    FilterChip(
                        selected = selectedFilter == item,
                        onClick = { onSelectFilter(item) },
                        label = { Text(filterLabel(item)) },
                    )
                }
                FilterChip(
                    selected = showPresets,
                    onClick = onTogglePresets,
                    leadingIcon = {
                        Icon(Icons.Default.AutoFixHigh, contentDescription = null, modifier = Modifier.size(15.dp))
                    },
                    label = { Text(presetsLabel) },
                )
            }
            Text(
                text = hintText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            statusMessage?.takeIf { it.isNotBlank() }?.let { msg ->
                ManagerErrorBanner(message = msg, isError = isErrorStatus, onDismiss = onDismissStatus)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            LazyColumn(
                modifier = Modifier.heightIn(max = 440.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = listContent,
            )
        }
    }
}

@Composable
internal fun <P> RulePresetsCard(
    title: String,
    presets: List<P>,
    isAdded: (P) -> Boolean,
    onAdd: (P) -> Unit,
    itemContent: @Composable ColumnScope.(P) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            presets.forEach { preset ->
                val added = isAdded(preset)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        itemContent(preset)
                    }
                    OutlinedButton(onClick = { onAdd(preset) }, enabled = !added) {
                        Text(if (added) "已添加" else "添加")
                    }
                }
            }
        }
    }
}

@Composable
internal fun RuleToggleCard(
    enabled: Boolean,
    readOnly: Boolean,
    onClick: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onRequestDelete: () -> Unit,
    deleteContentDescription: String,
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant,
    content: @Composable ColumnScope.() -> Unit,
) {
    ManagerItemCard(onClick = onClick, enabled = enabled, borderColor = borderColor) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                content = content,
            )
            // Always show Switch (including imported .claude rules so users can disable untrusted repo entries).
            Switch(checked = enabled, onCheckedChange = onToggleEnabled)
            if (!readOnly) {
                IconButton(onClick = onRequestDelete, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = deleteContentDescription,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun RuleEditorScopeChips(
    isGlobal: Boolean,
    isProject: Boolean,
    workspaceId: String?,
    hasWorkspace: Boolean,
    readOnly: Boolean,
    onSelectGlobal: () -> Unit,
    onSelectProject: () -> Unit,
) {
    Text("作用域", style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
            selected = isGlobal,
            onClick = { if (!readOnly) onSelectGlobal() },
            enabled = !readOnly,
            label = { Text("全局") },
        )
        FilterChip(
            selected = isProject,
            onClick = { if (!readOnly && hasWorkspace) onSelectProject() },
            enabled = !readOnly && hasWorkspace,
            label = { Text(if (workspaceId != null) "项目 ($workspaceId)" else "项目") },
        )
    }
}

@Composable
internal fun RuleReadOnlyNotice(sourceLabel: String, verb: String) {
    Text(
        text = "该规则自动${verb}自 ${sourceLabel.ifBlank { ".claude/settings.json" }}，仅只读生效，不会修改原文件。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.tertiary,
    )
}

@Composable
internal fun RuleEditorDismissButtons(
    showDelete: Boolean,
    isReadOnly: Boolean,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (showDelete) {
            TextButton(onClick = onDelete) { Text("删除", color = MaterialTheme.colorScheme.error) }
        }
        if (!isReadOnly) {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    }
}
