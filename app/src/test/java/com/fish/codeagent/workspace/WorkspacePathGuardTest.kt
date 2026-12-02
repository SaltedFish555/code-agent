package com.fish.codeagent.workspace

import com.fish.codeagent.common.PathConfinement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class WorkspacePathGuardTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `resolves relative and guest absolute paths inside workspace`() {
        val ws = tmp.newFolder("demo")
        val guard = WorkspacePathGuard(ws, "/root/workspace/demo")

        val f1 = guard.resolve("src/main.py")
        assertEquals("src/main.py", guard.relativeDisplayPath(f1))

        val f2 = guard.resolve("/root/workspace/demo/src/main.py")
        assertEquals(f1.path, f2.path)

        assertEquals("/root/workspace/demo", guard.resolveGuestCwd(null))
        assertEquals("/root/workspace/demo/src", guard.resolveGuestCwd("src"))
    }

    @Test(expected = SecurityException::class)
    fun `blocks dot-dot traversal outside workspace`() {
        val ws = tmp.newFolder("demo")
        val guard = WorkspacePathGuard(ws, "/root/workspace/demo")
        guard.resolve("../secret.txt")
    }

    @Test(expected = SecurityException::class)
    fun `blocks external absolute paths`() {
        val ws = tmp.newFolder("demo")
        val guard = WorkspacePathGuard(ws, "/root/workspace/demo")
        guard.resolve("/etc/passwd")
    }

    @Test
    fun `blocks symlink pointing outside workspace`() {
        val outside = tmp.newFolder("outside")
        File(outside, "leak.txt").writeText("secret")
        val ws = tmp.newFolder("demo")
        Files.createSymbolicLink(File(ws, "escape").toPath(), outside.toPath())

        val guard = WorkspacePathGuard(ws, "/root/workspace/demo")
        var blocked = false
        try {
            guard.resolve("escape/leak.txt")
        } catch (_: SecurityException) {
            blocked = true
        }
        assertTrue("Expected symlink escape to be blocked", blocked)
    }

    @Test
    fun `blocks symlink to sensitive file inside workspace`() {
        val ws = tmp.newFolder("demo_sens")
        val envFile = File(ws, ".env").apply { writeText("API_KEY=secret") }
        Files.createSymbolicLink(File(ws, "innocent.txt").toPath(), envFile.toPath())

        val guard = WorkspacePathGuard(ws, "/root/workspace/demo", protectSensitiveFiles = true)
        var blocked = false
        try {
            guard.resolve("innocent.txt")
        } catch (_: SecurityException) {
            blocked = true
        }
        assertTrue("Symlink to .env must be blocked by sensitive file guard", blocked)
        assertTrue(guard.isSensitiveProtected(File(ws, "innocent.txt")))
    }

    @Test
    fun `blocks sibling prefix directory root2 and handles double slash and null bytes`() {
        val root1 = tmp.newFolder("root")
        val root2 = tmp.newFolder("root2")
        File(root2, "secret.txt").writeText("other")
        Files.createSymbolicLink(File(root1, "to_root2").toPath(), root2.toPath())

        val guard = WorkspacePathGuard(root1, "/root/workspace/root", protectSensitiveFiles = true)

        var siblingBlocked = false
        try {
            guard.resolve("../root2/secret.txt")
        } catch (_: SecurityException) {
            siblingBlocked = true
        }
        assertTrue(siblingBlocked)

        var guestSiblingBlocked = false
        try {
            guard.resolve("/root/workspace/root2/secret.txt")
        } catch (_: SecurityException) {
            guestSiblingBlocked = true
        }
        assertTrue(guestSiblingBlocked)

        var linkSiblingBlocked = false
        try {
            guard.resolve("to_root2/secret.txt")
        } catch (_: SecurityException) {
            linkSiblingBlocked = true
        }
        assertTrue(linkSiblingBlocked)

        // Double slash in guest path resolves inside workspace cleanly
        val doubleSlash = guard.resolve("/root/workspace/root//src/app.kt")
        assertEquals("src/app.kt", guard.relativeDisplayPath(doubleSlash))

        // Null byte rejected with SecurityException
        var nullBlocked = false
        try {
            guard.resolve("src/app.kt\u0000.txt")
        } catch (_: SecurityException) {
            nullBlocked = true
        }
        assertTrue(nullBlocked)
    }

    @Test
    fun `blocks dangling symlink pointing outside workspace and handles non-canonical host paths`() {
        val ws = tmp.newFolder("demo_dangling")
        val outsideNonExistent = File(tmp.root, "nonexistent_outside/secret.txt")
        Files.createSymbolicLink(File(ws, "dangling_escape").toPath(), outsideNonExistent.toPath())

        val guard = WorkspacePathGuard(ws, "/root/workspace/demo", protectSensitiveFiles = true)
        var blocked = false
        try {
            guard.resolve("dangling_escape")
        } catch (_: SecurityException) {
            blocked = true
        }
        assertTrue("Dangling symlink escaping workspace must throw SecurityException", blocked)

        // Non-canonical path (containing ./ or ../) still produces accurate relative path for sensitive check
        val nonCanonical = File(ws, "sub/../.ssh/id_rsa")
        assertEquals(".ssh/id_rsa", guard.relativeDisplayPath(nonCanonical))
        assertTrue(guard.isSensitiveProtected(nonCanonical))
        assertFalse(guard.isSensitiveProtected(File(ws, "sub/../src/Main.kt")))
    }

    @Test
    fun `blocks dangling relative symlink reached through nested in-workspace dir symlink`() {
        val ws = tmp.newFolder("demo_nested_dangling")
        val nested = File(ws, "a/b").apply { mkdirs() }
        // In-workspace dir symlink back to workspace root
        Files.createSymbolicLink(File(nested, "back").toPath(), ws.toPath())
        // Dangling symlink at workspace root pointing outside workspace via relative ..
        Files.createSymbolicLink(File(ws, "escape").toPath(), java.nio.file.Paths.get("../pwned.txt"))

        val guard = WorkspacePathGuard(ws, "/root/workspace/demo", protectSensitiveFiles = true)
        var blocked = false
        try {
            guard.resolve("a/b/back/escape")
        } catch (_: SecurityException) {
            blocked = true
        }
        assertTrue("Dangling symlink via nested in-workspace dir symlink must be blocked", blocked)
    }

    @Test
    fun `isSensitiveProtected detects non-existent file under symlinked sensitive dir and isConfinedWithin blocks non-existent root under symlink ancestor`() {
        val ws = tmp.newFolder("demo_sens_sym_dir")
        val sshDir = File(ws, ".ssh").apply { mkdirs() }
        Files.createSymbolicLink(File(ws, "docs").toPath(), sshDir.toPath())

        val guard = WorkspacePathGuard(ws, "/root/workspace/demo", protectSensitiveFiles = true)
        val nonExistentUnderSymlink = File(ws, "docs/id_rsa")
        assertFalse(nonExistentUnderSymlink.exists())
        assertTrue(
            "Non-existent file under symlinked .ssh dir must still be flagged as sensitive",
            guard.isSensitiveProtected(nonExistentUnderSymlink),
        )

        // PathConfinement.isConfinedWithin must reject non-existent allowedRoot under symlinked ancestor
        val outside = tmp.newFolder("outside_confined")
        Files.createSymbolicLink(File(ws, "link_out").toPath(), outside.toPath())
        val nonExistentRoot1 = File(ws, "link_out/sub")
        assertFalse(
            "Non-existent allowedRoot directly below symlink must be rejected",
            PathConfinement.isConfinedWithin(File(nonExistentRoot1, "file.md"), nonExistentRoot1),
        )

        val existingOutsideSub = File(outside, "existing_sub").apply { mkdirs() }
        assertTrue(existingOutsideSub.isDirectory)
        val nonExistentRoot2 = File(ws, "link_out/existing_sub/missing_root")
        assertFalse(
            "Non-existent allowedRoot under nested symlink ancestor must be rejected",
            PathConfinement.isConfinedWithin(File(nonExistentRoot2, "file.md"), nonExistentRoot2),
        )

        // Legitimate non-existent root under real directory still passes
        val legitRoot = File(ws, "fresh_dir/nested")
        assertTrue(PathConfinement.isConfinedWithin(File(legitRoot, "file.md"), legitRoot))
    }
}
