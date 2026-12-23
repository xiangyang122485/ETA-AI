package io.github.mangi.eta.plugin

import java.io.File

internal object PluginStoragePaths {
    fun terminalRootfs(filesDir: File, ownerId: String, rootfsKey: String, backend: TerminalRootfsBackend): File {
        val relative = when (backend) {
            TerminalRootfsBackend.CHROOT -> "terminal-user/chroot/plugins/$ownerId/$rootfsKey/rootfs"
            TerminalRootfsBackend.PROOT -> "terminal-user/proot/plugins/$ownerId/$rootfsKey/rootfs"
        }
        val root = File(filesDir, "terminal-user").canonicalFile.toPath()
        return File(filesDir, relative).canonicalFile.also { target ->
            require(target.toPath().startsWith(root)) { "plugin rootfs path escapes private storage" }
        }
    }
}
