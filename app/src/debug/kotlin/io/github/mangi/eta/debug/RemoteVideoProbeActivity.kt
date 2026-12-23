package io.github.mangi.eta.debug

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import java.io.File

/** 前台对照：同一套文件解码 harness，只把运行位置从后台广播换成前台界面。 */
class RemoteVideoProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val view = TextView(this).apply {
            text = "probe running"
            textSize = 11f
        }
        setContentView(view)
        Thread {
            val report = runCatching { RemoteH264Variants.runFile(this) }
                .getOrElse { "probe_failed=${it.javaClass.simpleName}:${it.message}" }
            runCatching { File(filesDir, "remote-video-probe.txt").writeText(report + "\n") }
            runOnUiThread { view.text = report }
            Thread.sleep(4_000)
            finish()
        }.apply { isDaemon = true }.start()
    }
}
