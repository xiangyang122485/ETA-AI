package io.github.mangi.eta.ui.health

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.health.connect.client.HealthConnectClient
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType

/**
 * 健康数据的隐私说明页。
 *
 * Health Connect 在授权对话框里链到这里；Android 16 起，targetSdk 36 的应用缺少这个 Activity
 * 会导致授权流程被拒。它只负责说明用途并按需打开健康连接的设置页，不自己申请权限。
 */
class HealthPermissionsRationaleActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        content.addView(
            TextView(this).apply {
                text = getString(R.string.health_permissions_title)
                textSize = 22f
            },
        )
        content.addView(
            TextView(this).apply {
                text = getString(R.string.health_permissions_body)
                textSize = 15f
                setPadding(0, dp(16), 0, dp(24))
            },
        )
        content.addView(
            Button(this).apply {
                setText(R.string.health_permissions_open_settings)
                setOnClickListener { openHealthConnectSettings() }
            },
        )
        setContentView(ScrollView(this).apply { addView(content) })
    }

    private fun openHealthConnectSettings() {
        runCatching { startActivity(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)) }
            .onFailure {
                if (it !is ActivityNotFoundException) {
                    AndroidAgentLogger.warn("Health Connect settings failed: type=${it.safeLogType()}")
                }
            }
        // 说明页本身不承载授权结果，点开设置就退出，避免用户按返回时又落回一个空壳页面。
        finish()
    }
}
