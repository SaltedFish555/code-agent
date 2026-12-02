package com.fish.codeagent

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.fish.codeagent.agent.AgentNotificationManager
import com.fish.codeagent.ui.AppNavHost
import com.fish.codeagent.ui.theme.CodeAgentTheme

class MainActivity : ComponentActivity() {
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* optional permission; handled gracefully in AgentNotificationManager */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as CodeAgentApp).container
        if (savedInstanceState == null) {
            handleDeepLinkIntent(intent, container)
        }
        requestNotificationPermissionOnceIfNeeded()
        setContent {
            CodeAgentTheme {
                AppNavHost(container = container)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val container = (application as CodeAgentApp).container
        handleDeepLinkIntent(intent, container)
    }

    private fun handleDeepLinkIntent(intent: Intent?, container: AppContainer) {
        val convId = intent?.getLongExtra(AgentNotificationManager.EXTRA_CONVERSATION_ID, -1L) ?: -1L
        if (convId > 0L) {
            intent?.removeExtra(AgentNotificationManager.EXTRA_CONVERSATION_ID)
            container.requestOpenConversation(convId)
            container.notificationManager.clearAllAlerts()
        }
    }

    private fun requestNotificationPermissionOnceIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) return
        val prefs = getSharedPreferences("code_agent_ui", MODE_PRIVATE)
        if (prefs.getBoolean(KEY_NOTIF_PROMPTED, false)) return
        prefs.edit { putBoolean(KEY_NOTIF_PROMPTED, true) }
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    companion object {
        private const val KEY_NOTIF_PROMPTED = "notification_permission_prompted"
    }
}
