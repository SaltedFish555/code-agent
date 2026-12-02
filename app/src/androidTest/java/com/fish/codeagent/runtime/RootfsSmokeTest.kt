package com.fish.codeagent.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

@RunWith(AndroidJUnit4::class)
class RootfsSmokeTest {
    @Test
    fun prootRunsDebianCommandsAndEnforcesTimeout() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val paths = RuntimePaths.from(context)
        val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
        val installer = RootfsInstaller(paths, client)
        val runtime = LinuxRuntime(paths)

        if (!runtime.isReady()) {
            installer.installFromUrl(
                url = RootfsSource.DEFAULT_URL,
                expectedSha256 = RootfsSource.DEFAULT_SHA256,
                mirror = AptMirror.USTC,
            )
        }
        val state = installer.state.value
        assertTrue("Expected Ready state, got $state", state is InstallState.Ready)

        // Probe default seccomp first; if blocked by Android 17 seccomp filter, test fallback explicitly.
        var disableSeccomp = false
        var uname = runtime.exec("uname -m", timeout = 30.seconds, disableSeccomp = false)
        if (!uname.isSuccess) {
            val fallback = runtime.exec("uname -m", timeout = 30.seconds, disableSeccomp = true)
            assertTrue(
                "PRoot failed both default (${uname.exitCode}: ${uname.stderr}) and NO_SECCOMP (${fallback.exitCode}: ${fallback.stderr})",
                fallback.isSuccess,
            )
            disableSeccomp = true
            uname = fallback
        }
        assertEquals("aarch64", uname.stdout.trim())

        val osRelease = runtime.exec("cat /etc/os-release", timeout = 30.seconds, disableSeccomp = disableSeccomp)
        assertTrue("os-release failed: ${osRelease.stderr}", osRelease.isSuccess)
        assertTrue("Expected Debian in os-release: ${osRelease.stdout}", osRelease.stdout.contains("Debian"))

        val ioCheck = runtime.exec(
            "echo hello_proot > /tmp/probe.txt && cat /tmp/probe.txt",
            timeout = 30.seconds,
            disableSeccomp = disableSeccomp,
        )
        assertTrue("IO check failed: ${ioCheck.stderr}", ioCheck.isSuccess)
        assertEquals("hello_proot", ioCheck.stdout.trim())

        val timeoutCheck = runtime.exec("sleep 30", timeout = 2.seconds, disableSeccomp = disableSeccomp)
        assertTrue("Expected timeoutCheck to time out", timeoutCheck.timedOut)

        val aptUpdate = runtime.exec("apt-get update", timeout = 120.seconds, disableSeccomp = disableSeccomp)
        assertTrue(
            "apt-get update failed (${aptUpdate.exitCode}): stdout=${aptUpdate.stdout} stderr=${aptUpdate.stderr}",
            aptUpdate.isSuccess,
        )
    }
}
