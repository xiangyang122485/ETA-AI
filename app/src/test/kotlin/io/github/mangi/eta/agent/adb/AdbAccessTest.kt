package io.github.mangi.eta.agent.adb

import io.github.mangi.eta.agent.device.LocalNetworkPermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * adb 接入层的纯逻辑：状态映射、设备名解析、执行身份描述。
 *
 * 这几段决定设置页和用户看到的说法，必须能离线验证；真正的连接行为由
 * [AdbWireProbeTest] 对着真机 adbd 测。
 */
class AdbAccessTest {

    /**
     * 状态合并的语义：给了新值的字段换掉，没给的保持现状。
     *
     * 这条看着像小事，实际钉的是"正在连接"那个转圈能不能停下来——写这条状态的线程不止一个
     * （连接与释放走锁，配对那条不走），以前是先整体读出来、改完再整体写回，两次写交错时
     * 后写的那一份会把先写的字段整份盖掉。现在合并只在 CAS 里做一次，字段级合并本身要能核对。
     */
    @Test
    fun stateMergeReplacesOnlyTheFieldsActuallyGiven() {
        val base = AdbAccessState(
            enabled = true,
            status = AdbAccessStatus.CONNECTED,
            endpoint = "127.0.0.1:37261",
            principal = "uid=2000(shell)",
            detail = "",
            isBusy = true,
        )
        val merged = base.mergedWith(status = AdbAccessStatus.DISCONNECTED, detail = "对端关闭", isBusy = false)
        assertEquals(AdbAccessStatus.DISCONNECTED, merged.status)
        assertEquals("对端关闭", merged.detail)
        assertFalse(merged.isBusy)
        assertEquals("没给的字段不许被动到：endpoint 是界面上那一行", "127.0.0.1:37261", merged.endpoint)
        assertEquals("principal 说明\"上一条命令是谁跑的\"，不能被一次状态更新抹掉", "uid=2000(shell)", merged.principal)
        assertTrue("开关状态由 setEnabled 负责，合并不能顺手改它", merged.enabled)

        val untouched = base.mergedWith()
        assertEquals("一次都不给新值时应当原样返回", base, untouched)
    }

    @Test
    fun authorization_failures_are_mapped_to_the_needs_consent_status() {
        assertEquals(AdbAccessStatus.NEEDS_AUTHORIZE, adbStatusFor(AdbException.CODE_AUTH_DENIED))
        assertEquals(AdbAccessStatus.NEEDS_AUTHORIZE, adbStatusFor(AdbException.CODE_NO_KEY))
        assertEquals(AdbAccessStatus.UNAVAILABLE, adbStatusFor(AdbException.CODE_UNREACHABLE))
        assertEquals(AdbAccessStatus.FAILED, adbStatusFor(AdbException.CODE_PROTOCOL))
        assertEquals(AdbAccessStatus.FAILED, adbStatusFor(AdbException.CODE_TLS))
    }

    /**
     * 配不上时界面那一行是"配对失败："加上 AdbPairingClient 给的具体形状。
     *
     * 这条映射盯的是归因：以前 `start()` 只回一个布尔，码输错、对端包头不合规、通道被对端
     * 关掉三种形状都落成同一句"手机拒绝了这次配对：配对码可能已经过期"，而码输错时让人
     * 重开一次页面毫无用处——他现在看到的必须是这一次的失败原因。
     */
    @Test
    fun pairing_failures_keep_the_pairing_row_and_their_own_reason() {
        assertEquals(AdbAccessStatus.PAIR_FAILED, adbStatusFor(AdbException.CODE_PAIRING_FAILED))
    }

    /** adbd 用 TLS alert 拒绝陌生 key，这种情况要引导去配对，而不是"等手机点允许"。 */
    @Test
    fun untrusted_key_is_a_pairing_problem_not_a_consent_problem() {
        assertEquals(AdbAccessStatus.NEEDS_PAIRING, adbStatusFor(AdbException.CODE_KEY_UNTRUSTED))
        // 真机（vivo 测试机 / adbd 37.0.1）实测：错误在握手之后的第一次读才冒出来，
        // 所以判断必须看整条 cause 链，而不是只看抛出的那一层。
        val measured = java.io.IOException(
            "Read error: ssl=0xb400007a0e809298: Failure in SSL library, usually a protocol error " +
                "error:10000416:SSL routines:OPENSSL_internal:SSLV3_ALERT_CERTIFICATE_UNKNOWN " +
                "(external/boringssl/src/ssl/tls_record.cc:484 0xb40000798e888e70:0x00000003)",
        )
        assertEquals(
            AdbException.CODE_KEY_UNTRUSTED,
            adbTlsErrorCode(measured, AdbException.CODE_UNREACHABLE),
        )
        assertEquals(AdbException.CODE_TLS, adbTlsErrorCode(java.io.IOException("Read timed out"), AdbException.CODE_TLS))
    }

    @Test
    fun pairing_code_accepts_only_six_digits_after_ignoring_separators() {
        assertEquals("123456", adbPairCodeOf("123456"))
        assertEquals("123456", adbPairCodeOf("123 456"))
        assertEquals(null, adbPairCodeOf("12345"))
        assertEquals(null, adbPairCodeOf("1234567"))
        assertEquals(null, adbPairCodeOf("配对码"))
    }

    @Test
    fun device_label_prefers_the_market_name_over_the_internal_codename() {
        val banner = "device::ro.product.name=TESTDEV;ro.product.model=TESTMODEL;" +
            "ro.product.marketname=Eta Phone;features=shell_v2,cmd"
        assertEquals("Eta Phone", deviceLabelOf(banner))
    }

    /** 真机（vivo 测试机 / adbd 37.0.1）回送的就是这种没有 marketname 的横幅。 */
    @Test
    fun device_label_falls_back_to_the_fields_the_device_actually_sends() {
        assertEquals(
            "TESTMODEL",
            deviceLabelOf("device::ro.product.name=TESTDEV;ro.product.model=TESTMODEL;features=shell_v2,cmd"),
        )
        assertEquals("TESTDEV", deviceLabelOf("device::ro.product.name=TESTDEV;features=shell_v2"))
    }

    @Test
    fun device_label_ignores_features_and_unusable_fields() {
        assertEquals("", deviceLabelOf("device::features=shell_v2,cmd,stat_v2"))
        assertEquals("", deviceLabelOf(""))
        assertEquals("", deviceLabelOf("device::ro.product.model=;features=cmd"))
    }

    /**
     * Android 17 起 NsdManager 需要「局域网访问」权限；没有权限时发现一定超时，
     * 不能把"我们没权限"讲成"无线调试没开"。
     */
    @Test
    fun missing_local_network_permission_is_named_instead_of_blaming_wireless_debugging() {
        val hint = loopbackDiscoveryFailure(LocalNetworkPermission.AccessState.DENIED)
        assertNotNull("缺局域网权限时必须有专门说法", hint)
        assertTrue("提示要点名是哪个权限", hint!!.contains("局域网访问"))
        assertFalse("不能退回到「无线调试没开」那套说法", hint.contains("请在系统设置里开启"))
        assertNull(loopbackDiscoveryFailure(LocalNetworkPermission.AccessState.GRANTED))
        assertNull(loopbackDiscoveryFailure(LocalNetworkPermission.AccessState.NOT_REQUIRED))
    }

    @Test
    fun principal_reports_the_uid_that_adbd_really_ran_as() {
        assertEquals("uid=2000(shell)", adbPrincipalOf("2000\n"))
        assertEquals("uid=0(root)", adbPrincipalOf("0"))
        assertEquals("", adbPrincipalOf("adb shell 不可用"))
    }
}
