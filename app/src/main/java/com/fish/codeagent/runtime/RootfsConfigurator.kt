package com.fish.codeagent.runtime

import com.fish.codeagent.common.PathConfinement
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

object RootfsConfigurator {
    fun configure(rootfsDir: File, fakeProcDir: File, mirror: AptMirror) {
        configureDnsAndHosts(rootfsDir)
        configureApt(rootfsDir, mirror)
        configureWorkspaceAndShell(rootfsDir)
        createFakeProcFiles(fakeProcDir)
    }

    fun writeAptSources(rootfsDir: File, mirror: AptMirror) {
        val aptDir = File(rootfsDir, "etc/apt")
        val sourcesDir = File(aptDir, "sources.list.d")
        ensureDirWithinRoot(rootfsDir, sourcesDir)
        // Clear legacy sources.list to prevent duplicate-target warnings on Debian Trixie.
        writeRegularFile(rootfsDir, File(aptDir, "sources.list"), "# Managed by Code Agent; see sources.list.d/debian.sources\n")
        val deb822 = """
            Types: deb
            URIs: ${mirror.debianUri}
            Suites: trixie trixie-updates
            Components: main contrib non-free non-free-firmware
            Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg

            Types: deb
            URIs: ${mirror.securityUri}
            Suites: trixie-security
            Components: main contrib non-free non-free-firmware
            Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg
        """.trimIndent() + "\n"
        writeRegularFile(rootfsDir, File(sourcesDir, "debian.sources"), deb822)
    }

    private fun configureDnsAndHosts(rootfsDir: File) {
        val etc = File(rootfsDir, "etc")
        ensureDirWithinRoot(rootfsDir, etc)
        writeRegularFile(
            rootfsDir,
            File(etc, "resolv.conf"),
            "nameserver 223.5.5.5\nnameserver 119.29.29.29\nnameserver 8.8.8.8\n",
        )
        writeRegularFile(
            rootfsDir,
            File(etc, "hosts"),
            "127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n",
        )
    }

    private fun configureApt(rootfsDir: File, mirror: AptMirror) {
        val confDir = File(rootfsDir, "etc/apt/apt.conf.d")
        ensureDirWithinRoot(rootfsDir, confDir)
        writeRegularFile(
            rootfsDir,
            File(confDir, "99proot"),
            "APT::Sandbox::User \"root\";\nAcquire::Check-Valid-Until \"false\";\n",
        )
        writeAptSources(rootfsDir, mirror)
    }

    private fun configureWorkspaceAndShell(rootfsDir: File) {
        ensureDirWithinRoot(rootfsDir, File(rootfsDir, "root/workspace"))
        val tmpDir = File(rootfsDir, "tmp")
        ensureDirWithinRoot(rootfsDir, tmpDir)
        if (Files.isDirectory(tmpDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            DefaultPosixFileOps.chmod(tmpDir, 0b1_111_111_111)
        }
        ensureDirWithinRoot(rootfsDir, File(rootfsDir, "dev/shm"))

        val bashrc = File(rootfsDir, "root/.bashrc")
        if (!Files.exists(bashrc.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            (!Files.isSymbolicLink(bashrc.toPath()) && bashrc.length() == 0L)
        ) {
            writeRegularFile(
                rootfsDir,
                bashrc,
                """
                export LANG=C.UTF-8
                export TERM=xterm-256color
                export PS1='\[\e[1;36m\]debian\[\e[0m\]:\[\e[1;34m\]\w\[\e[0m\]# '
                alias ll='ls -la --color=auto'
                """.trimIndent() + "\n",
            )
        }
    }

    private fun createFakeProcFiles(fakeProcDir: File) {
        fakeProcDir.mkdirs()
        writeRegularFile(
            fakeProcDir,
            File(fakeProcDir, "stat"),
            "cpu  100 0 100 10000 0 0 0 0 0 0\ncpu0 100 0 100 10000 0 0 0 0 0 0\n" +
                "intr 0\nctxt 1000\nbtime 1700000000\nprocesses 100\nprocs_running 1\nprocs_blocked 0\n",
        )
        writeRegularFile(fakeProcDir, File(fakeProcDir, "loadavg"), "0.10 0.10 0.10 1/64 100\n")
        writeRegularFile(fakeProcDir, File(fakeProcDir, "uptime"), "3600.00 3500.00\n")
        writeRegularFile(
            fakeProcDir,
            File(fakeProcDir, "version"),
            "Linux version 6.6.0-android (code-agent@proot) #1 SMP PREEMPT\n",
        )
        writeRegularFile(
            fakeProcDir,
            File(fakeProcDir, "vmstat"),
            "nr_free_pages 100000\nnr_inactive_anon 1000\nnr_active_anon 1000\n" +
                "nr_inactive_file 1000\nnr_active_file 1000\n",
        )
    }

    private fun ensureDirWithinRoot(rootDir: File, dir: File) {
        rootDir.mkdirs()
        PathConfinement.createDirectoriesConfined(
            rootDir = rootDir.canonicalFile,
            targetDir = dir.toPath(),
            allowSymlinks = true,
            allowAbsoluteSymlinks = false,
        )
    }

    private fun writeRegularFile(rootDir: File, file: File, content: String) {
        rootDir.mkdirs()
        val canonicalRoot = rootDir.canonicalFile
        val rootPath = canonicalRoot.toPath()
        val realParent = file.parentFile?.let { parent ->
            PathConfinement.createDirectoriesConfined(
                rootDir = canonicalRoot,
                targetDir = parent.toPath(),
                allowSymlinks = true,
                allowAbsoluteSymlinks = false,
            )
        } ?: rootPath
        if (!realParent.startsWith(rootPath)) {
            throw IOException("Refusing to write file outside root: $file -> $realParent")
        }
        if (file.name == "." || file.name == "..") {
            throw IOException("Invalid target filename: $file")
        }
        val targetFile = File(realParent.toFile(), file.name)
        val targetPath = targetFile.toPath()
        if (Files.isSymbolicLink(targetPath)) Files.delete(targetPath)
        targetFile.writeText(content)
    }
}
