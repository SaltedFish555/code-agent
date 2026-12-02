package com.fish.codeagent.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.fish.codeagent.agent.TokenEstimator

private val CONTEXT_PRESETS = listOf(
    64_000 to "64k",
    128_000 to "128k",
    200_000 to "200k",
    256_000 to "256k",
    512_000 to "512k",
    1_000_000 to "1M",
)
private val MAX_OUTPUT_PRESETS: List<Pair<Int?, String>> = listOf(
    null to "默认",
    4_096 to "4k",
    8_192 to "8k",
    16_384 to "16k",
    32_768 to "32k",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ModelProfilesCard(
    uiState: SettingsUiState,
    onSaveProfile: (ModelProfile, String) -> Unit,
    onSelectActive: (String) -> Unit,
    onDeleteProfile: (String) -> Unit,
    onTestConnection: (baseUrl: String, apiKey: String, model: String, customHeaders: Map<String, String>) -> Unit,
    onClearConnectionProbe: () -> Unit = {},
) {
    val activeInit = uiState.settings.activeProfile
    var editingId by remember { mutableStateOf(uiState.settings.activeProfileId) }
    var isCreatingNew by remember { mutableStateOf(false) }
    var profileName by remember { mutableStateOf(activeInit.name) }
    var baseUrl by remember { mutableStateOf(activeInit.baseUrl) }
    var apiKey by remember { mutableStateOf(activeInit.apiKey) }
    var model by remember { mutableStateOf(activeInit.model) }
    var temperature by remember { mutableDoubleStateOf(activeInit.temperature) }
    var contextWindowText by remember { mutableStateOf(activeInit.contextWindowTokens.toString()) }
    var reasoningEffort by remember { mutableStateOf(activeInit.reasoningEffort) }
    var maxOutputTokensText by remember { mutableStateOf(activeInit.maxOutputTokens?.toString().orEmpty()) }
    var customHeadersText by remember { mutableStateOf(ModelProfile.formatHeadersText(activeInit.customHeaders)) }
    var systemPrompt by remember { mutableStateOf(uiState.settings.systemPrompt) }
    var showKey by remember { mutableStateOf(false) }
    var initialized by remember { mutableStateOf(false) }
    var lastSyncedActiveId by remember { mutableStateOf("") }
    var lastSyncedEffort by remember { mutableStateOf("") }

    fun loadIntoForm(profile: ModelProfile, creating: Boolean = false) {
        editingId = profile.id
        isCreatingNew = creating
        profileName = profile.name
        baseUrl = profile.baseUrl
        apiKey = profile.apiKey
        model = profile.model
        temperature = profile.temperature
        contextWindowText = profile.contextWindowTokens.toString()
        reasoningEffort = ModelProfile.normalizeReasoningEffort(profile.reasoningEffort)
        maxOutputTokensText = profile.maxOutputTokens?.toString().orEmpty()
        customHeadersText = ModelProfile.formatHeadersText(profile.customHeaders)
        if (!creating) {
            lastSyncedActiveId = profile.id
            lastSyncedEffort = reasoningEffort
        }
    }

    LaunchedEffect(
        uiState.isLoaded,
        uiState.settings.activeProfileId,
        uiState.settings.activeProfile.reasoningEffort,
        uiState.settings.profiles.size,
    ) {
        if (!uiState.isLoaded) return@LaunchedEffect
        val active = uiState.settings.activeProfile
        when {
            !initialized -> {
                loadIntoForm(active)
                systemPrompt = uiState.settings.systemPrompt
                initialized = true
            }
            !isCreatingNew && (uiState.settings.profiles.none { it.id == editingId } || active.id != lastSyncedActiveId) -> {
                loadIntoForm(active)
                onClearConnectionProbe()
            }
            !isCreatingNew && editingId == active.id && active.reasoningEffort != lastSyncedEffort -> {
                reasoningEffort = ModelProfile.normalizeReasoningEffort(active.reasoningEffort)
                lastSyncedEffort = reasoningEffort
            }
        }
    }

    val parsedWindow = contextWindowText.toIntOrNull()?.coerceIn(8_000, 2_000_000)
        ?: AppSettings.DEFAULT_CONTEXT_WINDOW_TOKENS
    val parsedMaxOutput = ModelProfile.normalizeMaxOutputTokens(maxOutputTokensText.toIntOrNull())

    SettingsSectionCard(title = "多模型配置档（OpenAI 兼容协议）") {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            uiState.settings.profiles.forEach { p ->
                val isActive = uiState.settings.activeProfileId == p.id
                FilterChip(
                    selected = !isCreatingNew && editingId == p.id,
                    onClick = {
                        loadIntoForm(p)
                        onSelectActive(p.id)
                    },
                    leadingIcon = if (isActive) {
                        { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(15.dp)) }
                    } else null,
                    label = { Text(p.name.ifBlank { p.model.ifBlank { "未命名" } }) },
                )
            }
            AssistChip(
                onClick = {
                    loadIntoForm(ModelProfile.newEmpty(), creating = true)
                    onClearConnectionProbe()
                },
                leadingIcon = { Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = { Text("新增配置") },
            )
        }

        OutlinedTextField(
            value = profileName,
            onValueChange = { profileName = it },
            label = { Text("配置名称（如 DeepSeek / GPT-4o / 中转）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = baseUrl,
            onValueChange = { baseUrl = it },
            label = { Text("Base URL") },
            placeholder = { Text("https://api.openai.com/v1") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (isNonLocalCleartextUrl(baseUrl)) {
            Text(
                text = "安全提示：当前地址使用明文 HTTP 且非本地/局域网地址，API Key 可能在公网明文传输，建议改用 HTTPS。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        SettingsSecretField(
            value = apiKey,
            onValueChange = { apiKey = it },
            label = "API Key（Keystore 加密存储）",
            visible = showKey,
            onToggleVisible = { showKey = !showKey },
            toggleDescription = if (showKey) "隐藏 Key" else "显示 Key",
        )
        OutlinedTextField(
            value = model,
            onValueChange = { model = it },
            label = { Text("模型名称") },
            placeholder = { Text("gpt-4o-mini / deepseek-chat") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        if (uiState.discoveredModels.isNotEmpty()) {
            Text("点击选用检测到的模型：", style = MaterialTheme.typography.labelSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                uiState.discoveredModels.forEach { m -> AssistChip(onClick = { model = m }, label = { Text(m) }) }
            }
        }

        Text(
            text = "上下文窗口（默认 256k · 自动压缩阈值 80% ≈ ${TokenEstimator.formatCompact((parsedWindow * 0.80).toInt())}）",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ChipOptionRow(
            items = CONTEXT_PRESETS,
            selected = CONTEXT_PRESETS.firstOrNull { it.first == parsedWindow },
            label = { it.second },
            onSelect = { contextWindowText = it.first.toString() },
            spacing = 6.dp,
        )
        OutlinedTextField(
            value = contextWindowText,
            onValueChange = { input -> contextWindowText = input.filter { it.isDigit() }.take(7) },
            label = { Text("自定义上下文窗口（tokens，范围 8,000 ~ 2,000,000）") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )

        Column {
            Text("Temperature：${"%.2f".format(temperature)}", style = MaterialTheme.typography.bodySmall)
            Slider(value = temperature.toFloat().coerceIn(0f, 2.0f), onValueChange = { temperature = it.toDouble() }, valueRange = 0f..2.0f)
        }

        Text(
            text = "推理强度（reasoning_effort · 不支持的接口会自动降级忽略）",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ChipOptionRow(
            items = ModelProfile.REASONING_EFFORT_OPTIONS,
            selected = ModelProfile.REASONING_EFFORT_OPTIONS.firstOrNull { it.first == reasoningEffort },
            label = { it.second },
            onSelect = { reasoningEffort = it.first },
            spacing = 6.dp,
        )

        Text(
            text = "最大输出 Token（max_tokens · 留空由模型默认决定）",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ChipOptionRow(
            items = MAX_OUTPUT_PRESETS,
            selected = MAX_OUTPUT_PRESETS.firstOrNull { it.first == parsedMaxOutput },
            label = { it.second },
            onSelect = { maxOutputTokensText = it.first?.toString().orEmpty() },
            spacing = 6.dp,
        )
        OutlinedTextField(
            value = maxOutputTokensText,
            onValueChange = { input -> maxOutputTokensText = input.filter { it.isDigit() }.take(7) },
            label = { Text("自定义最大输出 tokens（可选）") },
            placeholder = { Text("留空则不发送 max_tokens") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = customHeadersText,
            onValueChange = { customHeadersText = it },
            label = { Text("自定义 HTTP 请求头（可选 · Keystore 加密存储）") },
            placeholder = { Text("每行一条 Key: Value（如 X-Title: CodeAgent）") },
            minLines = 2,
            maxLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = systemPrompt,
            onValueChange = { systemPrompt = it },
            label = { Text("全局系统提示词（可选）") },
            maxLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(
                onClick = {
                    val saved = ModelProfile(
                        id = editingId,
                        name = profileName.trim().ifBlank { model.trim().ifBlank { "未命名配置" } },
                        baseUrl = baseUrl.trim(),
                        apiKey = apiKey.trim(),
                        model = model.trim(),
                        temperature = temperature,
                        contextWindowTokens = parsedWindow,
                        reasoningEffort = ModelProfile.normalizeReasoningEffort(reasoningEffort),
                        maxOutputTokens = parsedMaxOutput,
                        customHeaders = ModelProfile.parseHeadersText(customHeadersText),
                    )
                    isCreatingNew = false
                    lastSyncedActiveId = saved.id
                    lastSyncedEffort = saved.reasoningEffort
                    onSaveProfile(saved, systemPrompt)
                },
            ) { Text(if (isCreatingNew) "创建并启用" else "保存并启用") }

            OutlinedButton(
                onClick = { onTestConnection(baseUrl, apiKey, model, ModelProfile.parseHeadersText(customHeadersText)) },
                enabled = !uiState.testingConnection,
            ) {
                if (uiState.testingConnection) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                else Text("测试连接")
            }

            if (!isCreatingNew && uiState.settings.profiles.size > 1) {
                TextButton(
                    onClick = { onDeleteProfile(editingId) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Icon(Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text("删除", modifier = Modifier.padding(start = 2.dp))
                }
            }
        }

        uiState.connectionMessage?.takeIf { it.isNotBlank() }?.let { msg ->
            Text(
                text = msg,
                style = MaterialTheme.typography.bodySmall,
                color = if (msg.startsWith("连接成功")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
    }
}

internal fun isNonLocalCleartextUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (!trimmed.startsWith("http://", ignoreCase = true)) return false
    val hostPort = trimmed.substring(7).substringBefore('/').substringBefore('?').substringAfterLast('@')
    val host = (if (hostPort.startsWith("[")) hostPort.substringAfter('[').substringBefore(']') else hostPort.substringBefore(':'))
        .trimEnd('.').lowercase()
    if (host.isEmpty() || host == "localhost" || host == "::1" || host == "0:0:0:0:0:0:0:1" || host.endsWith(".local")) return false
    val octets = host.split('.').takeIf { it.size == 4 }?.map { p ->
        if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return true
        p.toIntOrNull()?.takeIf { it in 0..255 } ?: return true
    } ?: return true
    val (b0, b1) = octets[0] to octets[1]
    return !(b0 == 127 || b0 == 10 || (b0 == 192 && b1 == 168) || (b0 == 172 && b1 in 16..31) || (b0 == 100 && b1 in 64..127))
}
