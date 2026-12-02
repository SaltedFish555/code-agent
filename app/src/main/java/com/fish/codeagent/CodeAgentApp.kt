package com.fish.codeagent

import android.app.Application

class CodeAgentApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.notificationManager.register(this)
    }
}
