package io.github.mangi.eta.testing

import android.util.AtomicFile
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject

/**
 * `android.util.AtomicFile.finishWrite` 假定 POSIX 的 `rename` 会覆盖已存在的目标文件。
 * Windows 上 `File.renameTo` 遇到已存在目标会直接失败，而 Android 的实现只 `Log.e` 不抛异常，
 * 于是第二次写入会静默丢失——记忆、备份回滚这类"先写一次再覆盖"的用例会读到上一次的内容。
 *
 * 这里按 Android 的语义补齐：写 `.new` 后用 `REPLACE_EXISTING` 替换。只作用于 Robolectric
 * 测试，生产代码（真机 POSIX 文件系统）不走这条。
 */
@Implements(AtomicFile::class)
class ShadowPortableAtomicFile {
    @RealObject
    private lateinit var real: AtomicFile

    @Implementation
    protected fun startWrite(): FileOutputStream {
        val temp = tempFile()
        temp.parentFile?.mkdirs()
        return FileOutputStream(temp)
    }

    @Implementation
    protected fun finishWrite(str: FileOutputStream?) {
        if (str == null) return
        runCatching { str.fd.sync() }
        str.close()
        val base = real.baseFile
        val temp = tempFile()
        try {
            Files.move(temp.toPath(), base.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (failure: Exception) {
            // 宿主文件系统不支持替换式 move 时退回删除后重命名；仅测试环境，不要求原子性。
            base.delete()
            check(temp.renameTo(base)) { "Unable to rename ${temp.name} to ${base.name}" }
        }
    }

    @Implementation
    protected fun failWrite(str: FileOutputStream?) {
        runCatching { str?.close() }
        tempFile().delete()
    }

    private fun tempFile(): File = File(real.baseFile.parentFile, real.baseFile.name + ".new")
}
