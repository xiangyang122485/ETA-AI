package io.github.mangi.eta.testing

import org.junit.Assume.assumeTrue

/**
 * 这些用例真的起 `ProcessBuilder("sh", "-c", …)`：Windows 宿主上没有可执行的 POSIX sh，
 * 失败形状是退出码 -1 / 进程起不来，与要验的语义无关。宿主不具备条件时显式跳过，
 * 相关结论只能在 Linux/Android 侧或装了 sh 的宿主上验证；不许把环境缺失写成断言通过。
 */
fun assumePosixShell() {
    assumeTrue(
        "需要可执行的 POSIX sh（当前宿主上 ProcessBuilder(\"sh\") 起不来），相关用例只能在 Linux/Android 侧验证",
        posixShellAvailable,
    )
}

private val posixShellAvailable: Boolean by lazy {
    runCatching {
        ProcessBuilder("sh", "-c", "exit 0")
            .redirectErrorStream(true)
            .start()
            .waitFor() == 0
    }.getOrDefault(false)
}

/**
 * 这些用例验的是 Android/Linux 的路径语义（`/storage/...`、`/sdcard/...`）。
 * Windows 上 `File.canonicalPath` 会把它们解析成 `X:\storage\...`，判据整套失效，
 * 失败与实现无关，跳过即可；Linux/Android 侧照常跑。
 */
fun assumePosixFileSystem() {
    assumeTrue(
        "需要 POSIX 路径语义（Android/Linux）；Windows 上 canonicalPath 会把 /storage/... 解析成盘符路径",
        java.io.File.separatorChar == '/',
    )
}

/** 建符号链接需要额外权限：Windows 未开开发者模式时会抛 FileSystemException。 */
fun assumeSymbolicLinksSupported() {
    assumeTrue(
        "当前宿主不能创建符号链接（Windows 需开发者模式或管理员），解包断言无法验证",
        symbolicLinksSupported,
    )
}

private val symbolicLinksSupported: Boolean by lazy {
    runCatching {
        java.nio.file.Files.createTempDirectory("eta-symlink-probe").let { dir ->
            try {
                java.nio.file.Files.createSymbolicLink(dir.resolve("link"), dir.resolve("target"))
                true
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    }.getOrDefault(false)
}
