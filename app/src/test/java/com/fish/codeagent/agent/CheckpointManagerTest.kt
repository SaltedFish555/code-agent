package com.fish.codeagent.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CheckpointManagerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `snapshots preserve first pre-turn state and rollback restores modified and deletes new files`() = runBlocking {
        val appFiles = tmp.newFolder("files")
        val wsDir = tmp.newFolder("ws")
        val mgr = CheckpointManager(appFiles)

        val existing = File(wsDir, "app.py").apply { writeText("v1\n") }
        val newFile = File(wsDir, "created.py")

        // Edit existing file twice in the same turn
        mgr.snapshotBeforeWrite(1L, "turn_a", "demo", "app.py", existing)
        existing.writeText("v2\n")
        mgr.snapshotBeforeWrite(1L, "turn_a", "demo", "app.py", existing)
        existing.writeText("v3\n")

        // Create a brand new file in the same turn
        mgr.snapshotBeforeWrite(1L, "turn_a", "demo", "created.py", newFile)
        newFile.writeText("new\n")

        val summary = mgr.rollbackLastTurn(1L) { wsDir }.getOrThrow()
        assertEquals(1, summary.restoredCount)
        assertEquals(1, summary.deletedNewCount)
        assertEquals("v1\n", existing.readText())
        assertFalse(newFile.exists())
        assertTrue(mgr.latestCheckpoints.value[1L] == null)
    }
}
