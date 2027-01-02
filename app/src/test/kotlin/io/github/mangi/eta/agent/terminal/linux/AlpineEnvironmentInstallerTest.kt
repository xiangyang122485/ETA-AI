package io.github.mangi.eta.agent.terminal.linux

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.terminal.LinuxDistribution
import io.github.mangi.eta.agent.terminal.LinuxExecutionBackend

class AlpineEnvironmentInstallerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun artifactSelectionUsesFirstSupportedAbiWithPinnedIntegrityMetadata() {
        val artifact = AlpineEnvironmentInstaller.artifactForAbis(
            listOf("armeabi-v7a", "arm64-v8a", "x86_64"),
        )

        requireNotNull(artifact)
        assertEquals("3.24.1", artifact.version)
        assertTrue(artifact.fileName.endsWith("-aarch64.tar.gz"))
        assertTrue(artifact.url.startsWith("https://dl-cdn.alpinelinux.org/alpine/v3.24/"))
        assertEquals(
            listOf(
                "https://mirrors.aliyun.com/alpine/v3.24/releases/aarch64/alpine-minirootfs-3.24.1-aarch64.tar.gz",
            ),
            artifact.preferredUrls,
        )
        assertEquals(64, artifact.sha256.length)
        assertEquals(4_023_732L, artifact.sizeBytes)
    }

    @Test
    fun unsupportedAbiDoesNotGuessAnArtifact() {
        assertNull(AlpineEnvironmentInstaller.artifactForAbis(listOf("armeabi-v7a", "x86")))
    }

    @Test
    fun readinessUsesInstallerMarkerAndTracksCommonToolsSeparately() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val ready = File(rootfs, AlpineEnvironmentPaths.READY_MARKER)

        assertFalse(AlpineEnvironmentPaths.rootfsReady(rootfs.absolutePath))
        ready.writeText("version=3.24.1\n")
        assertTrue(AlpineEnvironmentPaths.rootfsReady(rootfs.absolutePath))
        assertFalse(AlpineEnvironmentPaths.commonToolsReady(rootfs.absolutePath))

        File(rootfs, AlpineEnvironmentPaths.COMMON_TOOLS_MARKER).writeText("3.24.1\n")
        assertFalse(AlpineEnvironmentPaths.commonToolsReady(rootfs.absolutePath))

        File(rootfs, AlpineEnvironmentPaths.COMMON_TOOLS_MARKER).writeText(
            "alpine=3.24.1\ntoolset=${AlpineEnvironmentPaths.TOOLSET_REVISION}\nprofiles=agent\n",
        )
        assertTrue(AlpineEnvironmentPaths.commonToolsReady(rootfs.absolutePath))
    }

    @Test
    fun baseToolsetContainsAgentEssentialsWithoutPythonOrInteractiveEditors() {
        val packages = AlpineEnvironmentInstaller.AGENT_PACKAGES

        assertTrue(packages.containsAll(listOf("ripgrep", "fd", "diffutils", "patch", "rsync")))
        assertFalse(packages.contains("python3"))
        assertFalse(packages.contains("uv"))
        assertFalse(packages.contains("nodejs"))
        assertFalse(packages.contains("npm"))
        assertFalse(packages.contains("vim"))
        assertFalse(packages.contains("nano"))
        assertEquals(packages.distinct(), packages)
    }

    @Test
    fun apkMirrorsKeepDomesticCandidatesBeforeOfficialFallback() {
        assertEquals(
            listOf(
                "https://mirrors.aliyun.com/alpine",
                "https://dl-cdn.alpinelinux.org/alpine",
            ),
            AlpineEnvironmentInstaller.APK_MIRROR_BASE_URLS,
        )
        val script = AlpineEnvironmentInstaller.apkMirrorScript()
        assertTrue(script.indexOf("mirrors.aliyun.com") < script.indexOf("dl-cdn.alpinelinux.org"))
        assertFalse(script.contains("mirrors.ustc.edu.cn"))
        assertFalse(script.contains("mirrors.tuna.tsinghua.edu.cn"))
        assertTrue(script.contains("apk add --no-cache --timeout 30"))
        assertTrue(script.contains("apk update --timeout 30"))
        assertFalse(script.contains("apk update && apk add --no-cache"))
    }

    @Test
    fun apkHelperExposesSplitInstallStages() {
        val script = AlpineEnvironmentInstaller.apkMirrorScript()

        assertTrue(script.contains("download) eta_action=download"))
        assertTrue(script.contains("install-offline) eta_action=install_offline"))
        assertTrue(script.contains("apk fetch --recursive --output /var/cache/apk"))
        assertTrue(script.contains("apk add --no-network --cache-dir /var/cache/apk"))
    }

    @Test
    fun apkMirrorScriptIsValidPosixShell() {
        assertValidPosixShell(AlpineEnvironmentInstaller.apkMirrorScript())
    }

    @Test
    fun rootfsInstallCommandActivatesRootfsAndWritesCleanResolvConf() {
        val workspace = temporaryFolder.newFolder("alpine-install")
        val archive = File(workspace, "alpine-minirootfs-3.24.1-aarch64.tar.gz").apply {
            writeText("fake-alpine-tarball")
        }
        val sha256 = sha256Hex(archive)
        val artifact = VerifiedArtifact(
            id = "alpine-minirootfs-test",
            version = "3.24.1",
            fileName = archive.name,
            url = "https://example.invalid/${archive.name}",
            sha256 = sha256,
            sizeBytes = archive.length(),
        )
        val environmentDir = File(workspace, "alpine").apply { mkdirs() }
        val rootfs = File(environmentDir, "rootfs")
        File(rootfs, "dev").mkdirs()
        val temporaryRootfs = File(environmentDir, "rootfs.installing")

        val command = AlpineEnvironmentInstaller.rootfsInstallCommand(
            artifact = artifact,
            archive = archive,
            rootfs = rootfs,
            temporaryRootfs = temporaryRootfs,
        )
        assertFalse(command.contains("<<"))
        assertValidPosixShell(command)

        val fakeBin = createFakeBusyBoxBin(workspace)
        val outputFile = File(workspace, "install.log")
        val process = ProcessBuilder("sh")
            .redirectErrorStream(true)
            .redirectOutput(outputFile)
            .apply {
                environment()["PATH"] = "${fakeBin.absolutePath}:${System.getenv("PATH")}"
            }
            .start()
        process.outputStream.use { it.write(command.toByteArray()) }
        assertTrue("rootfs install script timed out", process.waitFor(10, TimeUnit.SECONDS))
        assertEquals(outputFile.readText(), 0, process.exitValue())

        assertFalse(temporaryRootfs.exists())
        assertTrue(rootfs.isDirectory)
        assertTrue(File(rootfs, ".extracted").isFile)
        assertFalse(File(rootfs, "rootfs.installing").exists())
        assertEquals(
            listOf("nameserver 223.5.5.5", "nameserver 119.29.29.29", "nameserver 1.1.1.1"),
            File(rootfs, "etc/resolv.conf").readLines(),
        )
        assertEquals(
            listOf(
                "${AlpineEnvironmentInstaller.APK_MIRROR_BASE_URLS.first()}/v3.24/main",
                "${AlpineEnvironmentInstaller.APK_MIRROR_BASE_URLS.first()}/v3.24/community",
            ),
            File(rootfs, "etc/apk/repositories").readLines(),
        )
        val etaApk = File(rootfs, "usr/local/bin/eta-apk")
        assertTrue(etaApk.isFile)
        assertTrue(etaApk.canExecute())
        assertValidPosixShell(etaApk.readText())
        assertTrue(AlpineEnvironmentPaths.rootfsReady(rootfs.absolutePath))
        assertEquals(
            listOf("version=3.24.1", "sha256=$sha256"),
            File(rootfs, AlpineEnvironmentPaths.READY_MARKER).readLines(),
        )
    }

    @Test
    fun rootfsInstallFailureRejectsExitZeroWhenMarkerIsMissing() {
        val rootfs = temporaryFolder.newFolder("unactivated-alpine")

        assertEquals(
            AlpineInstallResult.Failed(
                AlpineInstallStage.EXTRACTING,
                AlpineEnvironmentInstaller.ENVIRONMENT_ACTIVATION_FAILED,
                "activation failed",
            ),
            AlpineEnvironmentInstaller.rootfsInstallFailure(0, rootfs) { "activation failed" },
        )
        assertEquals(
            AlpineInstallResult.Failed(AlpineInstallStage.EXTRACTING),
            AlpineEnvironmentInstaller.rootfsInstallFailure(69, rootfs) { "activation failed" },
        )

        File(rootfs, AlpineEnvironmentPaths.READY_MARKER).writeText("version=3.24.1\n")
        assertNull(AlpineEnvironmentInstaller.rootfsInstallFailure(0, rootfs) { "activation failed" })
    }

    @Test
    fun commonToolsInstallCommandIsValidPosixShellWithoutHeredoc() {
        val command = AlpineEnvironmentInstaller.commonToolsInstallCommand()
        assertFalse(command.contains("<<"))
        assertValidPosixShell(command)
    }

    private fun assertValidPosixShell(script: String) {
        val process = ProcessBuilder("sh", "-n").start()
        process.outputStream.use { it.write(script.toByteArray()) }
        assertEquals(0, process.waitFor())
    }

    private fun sha256Hex(file: File): String =
        MessageDigest.getInstance("SHA-256")
            .digest(file.readBytes())
            .joinToString("") { byte -> "%02x".format(byte) }

    private fun createFakeBusyBoxBin(workspace: File): File {
        val bin = File(workspace, "fake-bin").apply { mkdirs() }
        File(bin, "busybox").apply {
            writeText(
                """
                #!/bin/sh
                set -eu
                cmd="${'$'}1"
                shift
                case "${'$'}cmd" in
                  sha256sum)
                    if command -v sha256sum >/dev/null 2>&1; then
                      exec sha256sum "${'$'}@"
                    else
                      exec shasum -a 256 "${'$'}@"
                    fi
                    ;;
                  tar)
                    dest=""
                    prev=""
                    for arg in "${'$'}@"; do
                      if [ "${'$'}prev" = "-C" ]; then
                        dest="${'$'}arg"
                        prev=""
                        continue
                      fi
                      prev="${'$'}arg"
                    done
                    mkdir -p "${'$'}dest/etc/apk"
                    printf 'extracted\n' > "${'$'}dest/.extracted"
                    ;;
                  awk|mkdir|rm|chmod|ln|mv)
                    exec "${'$'}cmd" "${'$'}@"
                    ;;
                  *)
                    echo "unexpected busybox applet: ${'$'}cmd" >&2
                    exit 99
                    ;;
                esac
                """.trimIndent() + "\n",
            )
            check(setExecutable(true))
        }
        return bin
    }

    @Test
    fun ensurePackagesCommandSkipsAlreadyInstalledPackagesAndRefreshesHelperWhenMissing() {
        val alpineScript = linuxEnsurePackagesCommand(LinuxDistribution.ALPINE, listOf("openssh"))
        val debianScript = linuxEnsurePackagesCommand(
            LinuxDistribution.DEBIAN,
            listOf("openssh-client", "openssh-server"),
        )
        listOf(alpineScript, debianScript).forEach { script ->
            val syntax = ProcessBuilder("sh", "-n").start()
            syntax.outputStream.use { it.write(script.toByteArray()) }
            assertEquals(0, syntax.waitFor())
        }

        // 用伪造 apk 验证：包已安装时不触发网络安装，直接以 0 返回。
        val fakeBin = temporaryFolder.newFolder("fake-apk-bin")
        File(fakeBin, "apk").apply {
            writeText("#!/bin/sh\nif [ \"\$1\" = info ] && [ \"\$2\" = -e ] && [ \"\$3\" = openssh ]; then exit 0; fi\nexit 99\n")
            setExecutable(true)
        }
        val runInstalled = ProcessBuilder("sh", "-c", alpineScript).apply {
            environment()["PATH"] = "${fakeBin.absolutePath}:${System.getenv("PATH")}"
        }.start()
        assertEquals(0, runInstalled.waitFor())
    }

    @Test
    fun packageProfilesCoverExpectedToolchains() {
        val alpinePython = LinuxPackageProfiles.PYTHON.spec(LinuxDistribution.ALPINE)
        val debianPython = LinuxPackageProfiles.PYTHON.spec(LinuxDistribution.DEBIAN)
        assertTrue(alpinePython.packages.isEmpty())
        assertEquals(ManagedLinuxTool.UV, alpinePython.managedTool)
        assertTrue(alpinePython.setupScript.orEmpty().contains("uv python install --default --force"))
        assertTrue(debianPython.packages.isEmpty())
        assertEquals(ManagedLinuxTool.UV, debianPython.managedTool)
        assertTrue(debianPython.setupScript.orEmpty().contains("UV_PYTHON_BIN_DIR=/usr/local/bin"))
        // uv 的托管 CPython 从 GitHub Release 取，和 jadx/node 是同一类下载：镜像必须排在前面，
        // 但官方那条要留在 || 后面兜底——只有一条腿时镜像挂了 python 就装不上。
        listOf(alpinePython, debianPython).forEach { spec ->
            val script = spec.setupScript.orEmpty()
            assertTrue(
                "python 安装没有走镜像：$script",
                script.contains(
                    "UV_PYTHON_INSTALL_MIRROR=https://gh-proxy.com/" +
                        "https://github.com/astral-sh/python-build-standalone/releases/download",
                ),
            )
            val mirrorAt = script.indexOf("UV_PYTHON_INSTALL_MIRROR")
            val retryAt = script.indexOf("|| ")
            assertTrue("镜像那条不在兜底那条前面：$script", mirrorAt in 0 until retryAt)
            val fallback = script.substring(retryAt)
            assertTrue("兜底那条没重跑安装：$fallback", fallback.contains("uv python install --default --force"))
            assertFalse("兜底那条还带着镜像，等于没有第二条腿：$fallback", fallback.contains("UV_PYTHON_INSTALL_MIRROR"))
        }
        assertTrue(
            LinuxPackageProfiles.NODE.spec(LinuxDistribution.ALPINE).packages
                .containsAll(listOf("nodejs-current", "npm")),
        )
        assertEquals(
            ManagedLinuxTool.NODE,
            LinuxPackageProfiles.NODE.spec(LinuxDistribution.DEBIAN).managedTool,
        )
        // Node 官方 arm64 二进制依赖 libatomic.so.1，Debian 规格必须补装 libatomic1。
        assertTrue(
            LinuxPackageProfiles.NODE.spec(LinuxDistribution.DEBIAN).packages.contains("libatomic1"),
        )
        // Kimi Code 是纯 JavaScript 的 npm 包，跑在 Node profile 之上；始终装最新正式版。
        val kimi = LinuxPackageProfiles.KIMI
        assertEquals(listOf(LinuxPackageProfiles.NODE), kimi.dependsOn)
        LinuxDistribution.entries.forEach { distribution ->
            val script = kimi.spec(distribution).setupScript.orEmpty()
            assertTrue(script.contains("npm install -g"))
            assertTrue(script.contains("@moonshot-ai/kimi-code@latest"))
            assertTrue(script.contains("--prefix /usr/local"))
            assertTrue(script.contains("registry.npmmirror.com"))
        }
        LinuxDistribution.entries.forEach { distribution ->
            assertTrue(LinuxPackageProfiles.SSH.spec(distribution).packages.isNotEmpty())
        }
        LinuxPackageProfiles.ALL.forEach { profile ->
            assertTrue(profile.markerName.startsWith(".eta-"))
            profile.specs.values.forEach { spec ->
                assertEquals(spec.packages.distinct(), spec.packages)
            }
        }
        assertEquals(LinuxPackageProfiles.ALL.map { it.id }.distinct(), LinuxPackageProfiles.ALL.map { it.id })
    }

    /**
     * 编译工具链档的「就绪」= 在 guest 里真编真跑，不是包管理器返回 0。
     * 这里钉的是闸门本身还在不在：少一条编译/运行步骤，脚本会一路走完、标记照写，
     * 而设置页与 profiles= 就开始报一个没验证过的能力。
     */
    @Test
    fun toolchainProfileGatesReadinessOnCompilingAndRunning() {
        val toolchain = LinuxPackageProfiles.TOOLCHAIN
        assertTrue(
            "编译档的下载量级（Alpine 122 MB / Debian 90 MB，装完各 350/365 MB）撑不住默认 600 秒窗口",
            toolchain.timeoutSeconds > DEFAULT_PACKAGE_PROFILE_TIMEOUT_SECONDS,
        )
        LinuxDistribution.entries.forEach { distribution ->
            val packages = toolchain.spec(distribution).packages
            assertTrue("${distribution.wireName} 侧编译档包数异常：${packages.size}", packages.size >= 20)
            val markers = if (distribution == LinuxDistribution.ALPINE) {
                listOf("build-base", "make", "cmake", "ninja-build", "musl-dev", "linux-headers")
            } else {
                listOf("build-essential", "make", "cmake", "ninja-build", "libc6-dev", "linux-libc-dev")
            }
            assertTrue("${distribution.wireName} 侧编译档缺包：$packages", packages.containsAll(markers))
        }
        val alpine = toolchain.spec(LinuxDistribution.ALPINE).setupScript.orEmpty()
        val debian = toolchain.spec(LinuxDistribution.DEBIAN).setupScript.orEmpty()
        assertEquals("两侧就绪闸门必须是同一份判断，否则发行版之间的承诺不等价", alpine, debian)
        listOf(
            "gcc -O0", "g++ -O0", "make -s", "pkgconf --cflags --libs zlib",
            // 两个名字都要真用过：autotools 的 PKG_CHECK_MODULES 与 CMake 的 FindPkgConfig 找的是
            // `pkg-config`，只证明 `pkgconf` 会让「装完能配工程」这句话在链接阶段失真。
            "pkg-config --cflags --libs zlib",
            // autotools 要真配起来才算：说明里那句「另有 autotools」讲的不是 aclocal/automake 装上了，
            // 而是 configure.ac 现写一遍能 autoreconf、能 ./configure、能 make 出跑得对的程序。
            "autoreconf -i", "./configure", "etahello",
            "cmake -S", "cmake --build", "-G Ninja",
        ).forEach { step ->
            assertTrue("就绪脚本里没有 $step：$alpine", alpine.contains(step))
        }
        // 退出码是这套闸门唯一的信息来源：任何 || true / echo 兜底都会让失败写成就绪。
        assertFalse("就绪脚本吞掉了退出码：$alpine", alpine.contains("|| true"))
        assertEquals("就绪脚本必须把临时目录清掉", 2, Regex("rm -rf").findAll(alpine).count())
    }

    /** 一条语法错就整档装不上（脚本以 `set -e` 开头跑在 guest 里），这里先在宿主机上过一遍 `sh -n`。 */
    @Test
    fun toolchainSelfCheckScriptIsValidPosixShell() {
        assumePosixShell()
        val script = "set -e\n" +
            LinuxPackageProfiles.TOOLCHAIN.spec(LinuxDistribution.ALPINE).setupScript.orEmpty() + "\n"
        val process = ProcessBuilder("sh", "-n").start()
        process.outputStream.use { output -> output.write(script.toByteArray()) }
        assertEquals("`sh -n` 拒绝了就绪脚本：${process.inputStream.readBytes().decodeToString()}", 0, process.waitFor())
    }

    @Test
    fun packageProfileReadinessUsesItsOwnMarker() {
        val rootfs = temporaryFolder.newFolder("profile-rootfs")
        val profile = LinuxPackageProfiles.PYTHON

        assertFalse(linuxPackageProfileReady(rootfs, profile))
        File(rootfs, profile.markerName).writeText("profile=0\n")
        assertFalse(linuxPackageProfileReady(rootfs, profile))
        File(rootfs, profile.markerName).writeText("profile=${profile.revision}\n")
        assertTrue(linuxPackageProfileReady(rootfs, profile))
    }

    @Test
    fun pinnedUvAndNodeArtifactsUseLatestStableReleaseMetadata() {
        val alpineUv = PinnedLinuxToolArtifacts.artifactFor(
            ManagedLinuxTool.UV,
            LinuxDistribution.ALPINE,
            listOf("arm64-v8a"),
        )
        val debianUv = PinnedLinuxToolArtifacts.artifactFor(
            ManagedLinuxTool.UV,
            LinuxDistribution.DEBIAN,
            listOf("arm64-v8a"),
        )
        val debianNode = PinnedLinuxToolArtifacts.artifactFor(
            ManagedLinuxTool.NODE,
            LinuxDistribution.DEBIAN,
            listOf("arm64-v8a"),
        )

        requireNotNull(alpineUv)
        requireNotNull(debianUv)
        requireNotNull(debianNode)
        assertEquals("0.12.7", alpineUv.version)
        assertTrue(alpineUv.fileName.contains("musl"))
        assertEquals("0.12.7", debianUv.version)
        assertTrue(debianUv.fileName.contains("gnu"))
        assertEquals("26.8.1", debianNode.version)
        assertTrue(debianNode.url.startsWith("https://nodejs.org/"))
        assertTrue(debianNode.preferredUrls.single().startsWith("https://cdn.npmmirror.com/"))
        assertNull(
            PinnedLinuxToolArtifacts.artifactFor(
                ManagedLinuxTool.NODE,
                LinuxDistribution.ALPINE,
                listOf("arm64-v8a"),
            ),
        )
    }

    @Test
    fun apkAnalysisReadinessUsesCurrentMarker() {
        val rootfs = temporaryFolder.newFolder("analysis-rootfs")

        File(rootfs, AlpineEnvironmentPaths.APK_ANALYSIS_MARKER).writeText("profile=0\n")
        assertFalse(linuxApkAnalysisReady(rootfs))

        File(rootfs, AlpineEnvironmentPaths.APK_ANALYSIS_MARKER).writeText(
            "profile=${AlpineEnvironmentPaths.APK_ANALYSIS_REVISION}\n",
        )
        assertTrue(linuxApkAnalysisReady(rootfs))
    }

    @Test
    fun toolsInstallFailureClassifiesLaunchErrorsSeparatelyFromApkErrors() {
        assertEquals(
            AlpineEnvironmentInstaller.ToolsInstallFailure.StageFailure("LINUX_MOUNT_FAILED", R.string.linux_launch_mount_failed),
            AlpineEnvironmentInstaller.classifyToolsInstallFailure(
                InstallerCommandResult(125, "ETA_LINUX_MOUNT_FAILED:proc_mount"),
                LinuxExecutionBackend.CHROOT,
            ),
        )
        assertEquals(
            AlpineEnvironmentInstaller.ToolsInstallFailure.StageFailure("PROOT_WORKSPACE_FAILED", R.string.linux_proot_workspace_failed),
            AlpineEnvironmentInstaller.classifyToolsInstallFailure(
                InstallerCommandResult(125, "ETA_LINUX_MOUNT_FAILED:proot_workspace"),
                LinuxExecutionBackend.PROOT,
            ),
        )
        assertEquals(
            AlpineEnvironmentInstaller.ToolsInstallFailure.BusyBoxUnavailable,
            AlpineEnvironmentInstaller.classifyToolsInstallFailure(
                InstallerCommandResult(127, "ETA_LINUX_BUSYBOX_MISSING"),
                LinuxExecutionBackend.CHROOT,
            ),
        )
        assertEquals(
            AlpineEnvironmentInstaller.ToolsInstallFailure.StageFailure("PROCESS_START_FAILED", R.string.linux_process_start_failed),
            AlpineEnvironmentInstaller.classifyToolsInstallFailure(
                InstallerCommandResult(-1, ""),
                LinuxExecutionBackend.CHROOT,
            ),
        )
        assertEquals(
            AlpineEnvironmentInstaller.ToolsInstallFailure.StageFailure(null, null),
            AlpineEnvironmentInstaller.classifyToolsInstallFailure(
                InstallerCommandResult(70, "ERROR: unable to select packages"),
                LinuxExecutionBackend.CHROOT,
            ),
        )
    }
}
