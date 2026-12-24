package io.github.mangi.eta.plugin

import android.content.Context
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.kernel.EtaCoreKernel
import io.github.mangi.eta.kernel.EtaHostInfo
import io.github.mangi.eta.kernel.EtaHostInfoService
import io.github.mangi.eta.kernel.EtaHostServiceKeys
import io.github.mangi.eta.kernel.EtaScopedStorageService
import io.github.mangi.eta.kernel.EtaSkillCatalog
import io.github.mangi.eta.kernel.EtaSkillContent
import io.github.mangi.eta.kernel.EtaSkillSummary
import java.io.File

internal class AndroidHostInfoService(context: Context) : EtaHostInfoService {
    private val appContext = context.applicationContext

    override fun info(): EtaHostInfo {
        val packageInfo = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        return EtaHostInfo(
            applicationId = appContext.packageName,
            versionName = packageInfo.versionName.orEmpty(),
            versionCode = packageInfo.longVersionCode,
        )
    }
}

/** 把磁盘 Skills 暴露为只读宿主服务；不向插件泄露技能目录路径。 */
internal class AndroidSkillCatalog(context: Context) : EtaSkillCatalog {
    private val appContext = context.applicationContext

    override fun list(): List<EtaSkillSummary> = runCatching {
        SkillRuntime.createIndexService(appContext).listInstalledSkills().map { entry ->
            EtaSkillSummary(
                id = entry.id,
                name = entry.name,
                description = entry.description,
            )
        }
    }.getOrDefault(emptyList())

    override fun read(id: String): EtaSkillContent? = runCatching {
        val entry = SkillRuntime.createIndexService(appContext).findInstalledSkill(id) ?: return@runCatching null
        val loaded = SkillRuntime.createLoader(appContext).load(entry, "host:plugin") ?: return@runCatching null
        EtaSkillContent(
            id = entry.id,
            name = entry.name,
            bodyMarkdown = loaded.bodyMarkdown,
            references = loaded.loadedReferences,
        )
    }.getOrNull()
}

/** 主内核宿主服务的首次装配；每个进程只注册一次。 */
internal object EtaHostServiceInstaller {
    fun install(context: Context) {
        val services = EtaCoreKernel.services
        if (!services.isRegistered(EtaHostServiceKeys.HOST_INFO)) {
            services.provide(EtaHostServiceKeys.HOST_INFO, AndroidHostInfoService(context))
        }
        if (!services.isRegistered(EtaHostServiceKeys.SKILLS)) {
            services.provide(EtaHostServiceKeys.SKILLS, AndroidSkillCatalog(context))
        }
        if (!services.isRegistered(EtaHostServiceKeys.STORAGE)) {
            services.provide(
                EtaHostServiceKeys.STORAGE,
                EtaScopedStorageService(File(context.applicationContext.filesDir, "plugin-host-storage")),
            )
        }
        if (!services.isRegistered(EtaHostServiceKeys.EVENTS)) {
            services.provide(EtaHostServiceKeys.EVENTS, EtaCoreKernel.events)
        }
    }
}