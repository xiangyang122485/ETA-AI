package io.github.mangi.eta.agent.terminal.linux

import io.github.mangi.eta.agent.terminal.shellQuote
import io.github.mangi.eta.testing.assumePosixFileSystem
import io.github.mangi.eta.testing.assumePosixShell
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProotCommandBuilderTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun packagedExecutableReceivesQuotedGuestArgumentsAndPrivateLoader() {
        assumePosixFileSystem()
        assumePosixShell()
        val native = temporary.newFolder("native")
        File(native, "libproot_exec.so").apply {
            writeText("#!/bin/sh\nprintf '%s\\n' \"\$PROOT_LOADER\" \"\$PROOT_TMP_DIR\" \"\$@\"\n")
            setExecutable(true)
        }
        File(native, "libproot_loader.so").apply { writeText("loader"); setExecutable(true) }
        val workspace = File(temporary.root, "workspace 'with quotes")
        val tmp = File(temporary.root, "tmp")
        val rootfsDirectory = File(temporary.root, "rootfs 'quote").apply { mkdirs() }
        File(rootfsDirectory, LinuxEnvironmentPaths.READY_MARKER).writeText("ready")
        File(rootfsDirectory, "bin").mkdirs()
        File(rootfsDirectory, "bin/sh").apply {
            writeText("#!/bin/sh\n")
            setExecutable(true)
        }
        val rootfs = rootfsDirectory.path
        val command = "printf '%s' '\$(touch /unexpected)'"
        val script = ProotCommandBuilder.payload(rootfs, command, nativeDirectory = native, workspace = workspace.path, tempDirectory = tmp)
        val process = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
        val args = process.inputStream.bufferedReader().readLines()
        assertEquals(0, process.waitFor())
        assertEquals(File(native, "libproot_loader.so").path, args[0])
        assertEquals(tmp.path, args[1])
        assertTrue(args.contains(rootfs))
        assertTrue(args.contains("${workspace.path}:/workspace"))
        assertTrue(args.contains("--kill-on-exit"))
        assertEquals(command, args.last())
        assertTrue(workspace.isDirectory)
        assertFalse(script.contains("su -c"))
    }

    @Test fun missingReadyMarkerFailsBeforeGuestLaunch() {
        assumePosixFileSystem()
        assumePosixShell()
        val native = temporary.newFolder("native-no-marker")
        val marker = File(temporary.root, "proot-launched")
        File(native, "libproot_exec.so").apply {
            writeText("#!/bin/sh\ntouch ${shellQuote(marker.path)}\n")
            setExecutable(true)
        }
        File(native, "libproot_loader.so").apply { writeText("loader"); setExecutable(true) }
        val rootfs = temporary.newFolder("not-ready-rootfs")
        File(rootfs, "bin").mkdirs()
        File(rootfs, "bin/sh").apply { writeText("#!/bin/sh\n"); setExecutable(true) }

        val process = ProcessBuilder(
            "sh", "-c",
            ProotCommandBuilder.payload(
                rootfs.path,
                "touch /guest-ran",
                nativeDirectory = native,
                workspace = File(temporary.root, "workspace").path,
                tempDirectory = File(temporary.root, "tmp"),
            ),
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText().trim()

        assertEquals(127, process.waitFor())
        assertEquals("ETA_LINUX_ENVIRONMENT_NOT_READY", output)
        assertFalse(marker.exists())
    }

    @Test fun missingReadyMarkerIsRejectedByPayloadGuard() {
        val guard = ProotCommandBuilder.rootfsReadinessGuard("/custom/rootfs")

        assertTrue(guard.contains(LinuxEnvironmentPaths.READY_MARKER))
        assertTrue(guard.contains("'/custom/rootfs'/bin/sh"))
        assertTrue(guard.contains("ETA_LINUX_ENVIRONMENT_NOT_READY"))
    }

    @Test fun guestEnvironmentIncludesTheGameDirectories() {
        val environment = ProotCommandBuilder.guestEnvironment("dumb")

        assertTrue(environment.contains("PATH=${LinuxEnvironmentPaths.GUEST_PATH}"))
        assertTrue(LinuxEnvironmentPaths.GUEST_PATH.split(":").contains("/usr/games"))
    }

    @Test fun publicSharesRequireExplicitAndroidStorageGrant() {
        assumePosixFileSystem()
        assertFalse(ProotCommandBuilder.permittedSharedSource("/storage/emulated/0/Documents", false))
        assertFalse(ProotCommandBuilder.permittedSharedSource("/sdcard/Documents", false))
        assertTrue(ProotCommandBuilder.permittedSharedSource("/storage/emulated/0/Documents", true))
        assertTrue(ProotCommandBuilder.permittedSharedSource(temporary.root.path, false))
    }

    @Test fun missingNativeComponentsFailBeforeGuestLaunch() {
        assumePosixShell()
        val process = ProcessBuilder("sh", "-c", ProotCommandBuilder.payload("/rootfs", "echo hello", nativeDirectory = null)).start()
        assertEquals(127, process.waitFor())
        assertEquals("ETA_PROOT_UNAVAILABLE", process.errorStream.bufferedReader().readText().trim())
    }
}
