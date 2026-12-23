package io.github.mangi.eta.agent.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 清单是下载、校验与切换的唯一事实来源：摘要、大小、镜像与自检命令写错一条，
 * 都会在真机上变成「下载完成但装不上」或「装上了但命令不可用」。
 */
class RuntimeCatalogTest {
    private val families = RuntimeCatalog.families

    @Test
    fun familiesAndVersionsAreUnique() {
        assertEquals(families.map { it.id }.distinct(), families.map { it.id })
        assertTrue(
            "缺少运行时家族：${families.map { it.id }}",
            families.map { it.id }.toSet().containsAll(listOf("python", "node", "jdk", "go", "rust", "gradle")),
        )
        families.forEach { family ->
            assertTrue(family.displayName.isNotBlank())
            assertTrue("${family.id} 至少要有一个版本", family.versions.isNotEmpty())
            assertEquals(
                "${family.id} 的版本重复",
                family.versions.map { it.version }.distinct(),
                family.versions.map { it.version },
            )
            family.versions.forEach { version ->
                assertEquals(family.id, version.family)
                assertTrue(version.version.isNotBlank())
            }
        }
    }

    @Test
    fun artifactsArePinnedWithDigestAndSize() {
        families.flatMap { it.versions }.forEach { version ->
            assertTrue("${version.family} ${version.version} 没有制品", version.artifacts.isNotEmpty())
            version.artifacts.forEach { part ->
                val artifact = part.artifact
                assertTrue(artifact.url.startsWith("https://"))
                assertTrue("${artifact.id} 摘要不是 64 位小写十六进制", artifact.sha256.matches(Regex("[0-9a-f]{64}")))
                // Termux 运行库包最小只有 63 KB，按「非空且不像截断」卡住即可。
                assertTrue("${artifact.id} 大小异常", artifact.sizeBytes > 16L * 1024L)
                when (val payload = part.payload) {
                    is RuntimePayload.Tar ->
                        assertTrue("${artifact.id} 解包层数异常", payload.stripComponents in 0..3)
                    is RuntimePayload.DebJar -> {
                        assertTrue("${artifact.id} 不是 deb", artifact.fileName.endsWith(".deb"))
                        assertTrue("${artifact.id} 成员不是 jar", payload.memberSuffix.endsWith(".jar"))
                        assertTrue("${artifact.id} 落地文件名不是 jar", payload.fileName.endsWith(".jar"))
                    }
                    RuntimePayload.TermuxAapt2 ->
                        assertTrue("${artifact.id} 不是 deb", artifact.fileName.endsWith(".deb"))
                    is RuntimePayload.ZipMember -> {
                        assertTrue("${artifact.id} 不是 zip", artifact.fileName.endsWith(".zip"))
                        assertTrue("${artifact.id} 目标路径越界", ".." !in payload.relativePath.split('/'))
                    }
                    is RuntimePayload.ZipTree -> {
                        assertTrue("${artifact.id} 不是 zip", artifact.fileName.endsWith(".zip"))
                        assertTrue("${artifact.id} 解包层数异常", payload.stripComponents in 1..3)
                        assertTrue("${artifact.id} 没有可执行前缀", payload.executablePrefixes.isNotEmpty())
                    }
                }
                artifact.preferredUrls.forEach { mirror ->
                    assertTrue(mirror.startsWith("https://"))
                    assertTrue("${artifact.id} 的镜像不能等于官方地址", mirror != artifact.url)
                }
            }
            assertEquals(version.artifacts.sumOf { it.artifact.sizeBytes }, version.downloadBytes)
            assertTrue(
                "${version.family} ${version.version} 的占用估计小于下载量",
                version.installBytes > version.downloadBytes,
            )
        }
    }

    @Test
    fun selfCheckRunsADeclaredCommand() {
        families.flatMap { it.versions }.forEach { version ->
            assertTrue("${version.family} 没有自检命令", version.versionArgs.isNotEmpty())
            assertTrue(
                "${version.family} 的自检命令不在命令清单里",
                version.versionArgs.first() in version.commands,
            )
            assertTrue(version.versionExpect.isNotBlank())
            assertTrue("${version.family} 没有主命令", version.commands.firstOrNull()?.isNotBlank() == true)
        }
    }

    @Test
    fun everyFamilyExposesASupportedLookup() {
        families.forEach { family ->
            family.versions.forEach { version ->
                assertEquals(version, RuntimeCatalog.version(family.id, version.version))
            }
            assertEquals(family, RuntimeCatalog.family(family.id))
        }
    }

    /** 市场里点「下载」到自检通过，全靠这一档的摘要、大小与命令钉死。 */
    @Test
    fun gradleProfilePinsTheOfficialBinaryDistribution() {
        val version = RuntimeCatalog.version("gradle", "8.14.3")!!
        assertEquals(listOf("gradle"), version.commands)
        assertEquals(listOf("gradle", "--version"), version.versionArgs)
        assertEquals("8.14.3", version.versionExpect)
        assertEquals(listOf("java"), version.requiredCommands)

        val part = version.artifacts.single()
        assertEquals("gradle-8.14.3-bin.zip", part.artifact.fileName)
        assertEquals("https://services.gradle.org/distributions/gradle-8.14.3-bin.zip", part.artifact.url)
        assertEquals("bd71102213493060956ec229d946beee57158dbd89d0e62b91bca0fa2c5f3531", part.artifact.sha256)
        assertEquals(137_393_837L, part.artifact.sizeBytes)

        val payload = part.payload as RuntimePayload.ZipTree
        assertEquals("gradle-<版本>/ 下就是 bin 与 lib", 1, payload.stripComponents)
        assertEquals(listOf("bin/"), payload.executablePrefixes)
    }
}
