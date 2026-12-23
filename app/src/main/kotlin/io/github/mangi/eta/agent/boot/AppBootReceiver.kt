package io.github.mangi.eta.agent.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.ui.MainActivity

/**
 * 开机自启动：设置里打开后，系统完成启动时拉起 Eta 主界面。
 *
 * 是否真的能启动由系统决定：部分系统会拦后台启动，自启动管理也需要单独授权；
 * 这里只负责「用户开了就打」，失败只记日志，不重试、不留常驻进程。
 */
internal class AppBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val appContext = context.applicationContext
        Prefs.initLocal(appContext)
        Prefs.markBootCompleted()
        if (!Prefs.bootAutostartEnabled()) return
        val launch = Intent(appContext, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(AutostartVerification.EXTRA_FROM_BOOT, true)
        }
        runCatching { appContext.startActivity(launch) }
            .onFailure { error ->
                AndroidAgentLogger.warn("Boot autostart launch failed: ${error.safeLogType()}")
            }
    }
}
