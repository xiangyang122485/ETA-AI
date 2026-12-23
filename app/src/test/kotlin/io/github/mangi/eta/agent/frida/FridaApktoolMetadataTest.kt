package io.github.mangi.eta.agent.frida

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * apktool 3.x 给 aapt2 传 `--rename-resources-package` 时用的是 `resourcesInfo.packageName`；
 * 空串会让 aapt2 断言失败 abort（exit 134），所以空名下必须把整块删掉再回编译。
 */
class FridaApktoolMetadataTest {

    private val header = """
        version: 3.0.3
        apkFileName: probe.apk
        usesFramework:
          ids:
          - 1
        sdkInfo:
          minSdkVersion: 33
          targetSdkVersion: 36
    """.trimIndent() + "\n"

    @Test
    fun blankPackageNameDropsTheWholeResourcesInfoBlock() {
        val yaml = header + "resourcesInfo:\n  packageId: 0\n  packageName: \ndoNotCompress:\n- arsc\n"
        val result = FridaApktoolMetadata.normalizeResourcesInfo(yaml)
        assertNull(result.resourcesPackage)
        assertFalse(result.yaml.contains("resourcesInfo"))
        assertTrue(result.yaml.contains("sdkInfo:"))
        assertTrue(result.yaml.contains("doNotCompress:"))
        assertTrue(result.yaml.contains("- arsc"))
    }

    @Test
    fun namedResourcePackageIsKeptUntouched() {
        val block = "resourcesInfo:\n  packageId: 127\n  packageName: com.example.app\n"
        val yaml = header + block + "doNotCompress:\n- arsc\n"
        val result = FridaApktoolMetadata.normalizeResourcesInfo(yaml)
        assertEquals("com.example.app", result.resourcesPackage)
        assertEquals(yaml, result.yaml)
    }

    @Test
    fun quotedNameIsReportedWithoutQuotesAndYamlIsNotRewritten() {
        val yaml = header + "resourcesInfo:\n  packageId: 127\n  packageName: \"com.example.app\"\n"
        val result = FridaApktoolMetadata.normalizeResourcesInfo(yaml)
        assertEquals("com.example.app", result.resourcesPackage)
        assertEquals(yaml, result.yaml)
    }

    @Test
    fun missingBlockMeansNoResourcePackage() {
        val yaml = header
        val result = FridaApktoolMetadata.normalizeResourcesInfo(yaml)
        assertNull(result.resourcesPackage)
        assertEquals(yaml, result.yaml)
    }

    @Test
    fun blockAtEndOfFileWithoutFollowingKeysIsStillHandled() {
        val yaml = header + "resourcesInfo:\n  packageId: 0\n  packageName:\n"
        val result = FridaApktoolMetadata.normalizeResourcesInfo(yaml)
        assertNull(result.resourcesPackage)
        assertFalse(result.yaml.contains("resourcesInfo"))
    }
}
