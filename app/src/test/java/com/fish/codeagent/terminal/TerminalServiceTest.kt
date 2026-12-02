package com.fish.codeagent.terminal

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalServiceTest {
    @Test
    fun `shouldStopAfterStartCommand detects stopped or failed terminal states without blocking fresh startup`() {
        assertFalse(
            "Fresh initial state before ensureSession runs must keep foreground service alive",
            TerminalService.shouldStopAfterStartCommand(TerminalSessionState()),
        )
        assertFalse(
            "Active running session must keep foreground service alive",
            TerminalService.shouldStopAfterStartCommand(TerminalSessionState(isRunning = true)),
        )
        assertTrue(
            "User-stopped session must tear down queued onStartCommand foreground promotion",
            TerminalService.shouldStopAfterStartCommand(TerminalSessionState(isStoppedByUser = true)),
        )
        assertTrue(
            "Failed createNewSession (exitCode=-1, isRunning=false) must tear down queued onStartCommand",
            TerminalService.shouldStopAfterStartCommand(
                TerminalSessionState(isRunning = false, exitCode = -1, title = "环境未就绪"),
            ),
        )
        assertTrue(
            "Already-exited session (exitCode=0, isRunning=false) must tear down queued onStartCommand",
            TerminalService.shouldStopAfterStartCommand(
                TerminalSessionState(isRunning = false, exitCode = 0),
            ),
        )
    }
}
