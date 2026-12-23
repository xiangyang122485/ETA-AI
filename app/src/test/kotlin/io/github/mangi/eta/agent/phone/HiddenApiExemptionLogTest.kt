package io.github.mangi.eta.agent.phone

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 隐藏 API 豁免这一步的"不许静默"。
 *
 * 这句只在出事的时候有用：豁免没成，后面按名字反射的那几族（护眼接口、Wi-Fi 明文口令、剪贴板当前内容、
 * provider 桥）会一个接一个失败，而它们各自的报错说的是"设备不支持/身份不对/通道起不来"——
 * 全是真因的下游。原来这句整个吞掉异常，等于把唯一的上游线索也抹了（HANDOFF §九十(十) 第 2 条）。
 *
 * 收流时故意用 `autoFlush = false`：`System.out.flush()` 那行要是被删掉，这里就一个字也读不到。
 */
class HiddenApiExemptionLogTest {

    @Test
    fun theAttemptAlwaysLeavesExactlyOneLineAndNamesItsCause() {
        val buffer = ByteArrayOutputStream()
        val original = System.out
        System.setOut(PrintStream(buffer, false, Charsets.UTF_8))
        try {
            PhoneOperation.exemptHiddenApis()
        } finally {
            System.setOut(original)
        }
        val output = buffer.toString(Charsets.UTF_8)
        assertTrue("什么都没打印＝出事看不出来", output.isNotBlank())
        val lines = output.lines().filter { it.startsWith("[hidden]") }
        assertEquals(output, 1, lines.size)
        val line = lines.first()
        // 装上了就说装上；没装上就得把异常身份带出来——只说"失败"等于没说。
        assertTrue(line, line == "[hidden] exemptions installed" || line.matches(Regex("""\[hidden] exemptions unavailable \S+""")))
    }
}
