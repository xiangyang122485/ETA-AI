package io.github.mangi.eta.plugin

import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRuntimeRunExecutor
import io.github.mangi.eta.agent.tool.AgentLocalTools
import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.ui.app.reconcileInactivePluginPageRoutes
import io.github.mangi.eta.ui.navigation.AgentNavigator
import io.github.mangi.eta.ui.navigation.AppRoute
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EtapDemoPackageKernelLifecycleTest {
    @get:Rule
    val temporaryFolder = org.junit.rules.TemporaryFolder()

    @Test
    fun `real sample install activates skill then revoke rejects old generation and falls back`() {
        EtaKernel.shutdown()
        val filesRoot = temporaryFolder.newFolder("kernel-etap-files")
        val app = RuntimeEnvironment.getApplication()
        val preferencesPrefix = "plugin-demo-kernel-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }

        try {
            val packageFile = samplePackage()
            assertNotNull("Kernel should initialize with the Robolectric Android context", EtaKernel.install(context))

            val installedManifest = EtaKernel.installEtapPackage(ByteArrayInputStream(packageFile.readBytes()))
            val packageDirectory = File(filesRoot, "plugins/etap")
            val installedFile = File(packageDirectory, "${installedManifest.id}.etap")
            assertTrue("the real sample archive must be installed", installedFile.isFile)
            assertTrue("the installed archive must retain its local content pin", EtapPackageRepository(packageDirectory).verifyContent(installedFile))

            val host = requireNotNull(EtaKernel.pluginHost())
            val pluginId = installedManifest.id
            host.grantCapabilities(pluginId, setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS))
            val denied = runCatching { host.enable(pluginId, manual = true) }.exceptionOrNull()
            assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)
            assertTrue(EtaKernel.features(host).isEmpty())
            assertTrue("ungranted ETAP UI pages must remain hidden", EtaKernel.uiPages(host).isEmpty())

            host.grantCapabilities(pluginId, setOf(PluginCapability.UI))
            host.enable(pluginId, manual = true)
            val page = EtaKernel.uiPages(host).single { it.id == "eta.demo.kit.reading-card" }
            assertEquals("Eta Demo Reading Card", page.title)
            assertEquals(
                "Eta extensions are installed only when you choose, activated only after explicit capability grants, and removed from active surfaces when those grants are revoked.",
                page.resolvedSections().single().optString("text"),
            )
            val feature = EtaKernel.features(host).single { it.id == "eta.demo.reading-card" }
            assertEquals("Show reading card", feature.title)
            assertEquals(
                "Reading card: Eta extensions are installed only when you choose, activated only after explicit capability grants, and removed from active surfaces when those grants are revoked.",
                EtaKernel.runFeature(feature.id, host)?.message,
            )

            val skillEntry = EtaKernel.skillEntries(host).single { it.id == "eta.demo.style-guide" }
            val resolvedSkill = EtaKernel.pluginSkill(skillEntry, "kernel package acceptance", source = host)
            assertNotNull("the activated ETAP Skill must resolve through the production Kernel API", resolvedSkill)
            assertTrue(requireNotNull(resolvedSkill).bodyMarkdown.contains("Preserve the author's meaning"))

            val oldBinding = EtaKernel.agentToolBindings(host).single { it.contribution.name == "demo_text_stats" }
            val oldGeneration = oldBinding.activationGeneration
            assertTrue(host.isActive(pluginId, oldGeneration))

            val featureGeneration = requireNotNull(host.activationGeneration(pluginId))
            val pageRoute = AppRoute.PluginPage(page.id)
            val navigator = AgentNavigator(top.yukonga.miuix.kmp.nav.core.navBackStackOf(AppRoute.PluginSettings, pageRoute))
            host.revokeCapabilities(pluginId, setOf(PluginCapability.UI))
            reconcileInactivePluginPageRoutes(
                routes = navigator.backStack.filterIsInstance<AppRoute.PluginPage>(),
                activePageIds = EtaKernel.uiPages(host).map { it.id }.toSet(),
                navigator = navigator,
            )
            assertEquals("revoking UI must route away from the package page", AppRoute.PluginSettings, navigator.current())
            assertFalse("revoking UI must deactivate the package", host.isEnabled(pluginId))
            assertFalse("revoking UI must invalidate the feature generation", host.isActive(pluginId, featureGeneration))
            assertTrue("revoked feature contributions must disappear", EtaKernel.features(host).isEmpty())
            assertTrue("revoked ETAP UI pages must disappear", EtaKernel.uiPages(host).isEmpty())
            assertNull("revoked feature execution must fail closed", EtaKernel.runFeature(feature.id, host))

            host.grantCapabilities(pluginId, setOf(PluginCapability.UI))
            host.grantCapabilities(pluginId, setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS))
            host.enable(pluginId, manual = true)
            assertEquals("the feature returns after a newly authorized generation", feature.id, EtaKernel.features(host).single().id)
            assertEquals("eta.demo.kit.reading-card", EtaKernel.uiPages(host).single().id)
            host.disable(pluginId)
            assertTrue("disabled ETAP UI pages must disappear", EtaKernel.uiPages(host).isEmpty())
            host.enable(pluginId, manual = true)
            host.revokeCapabilities(pluginId, setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS, PluginCapability.UI))

            assertFalse("revoking declared capabilities must deactivate the package", host.isEnabled(pluginId))
            assertFalse("revocation must invalidate the prior generation", host.isActive(pluginId, oldGeneration))
            assertNull("an old-generation Skill index must stop resolving", EtaKernel.pluginSkill(skillEntry, "after revoke", source = host))
            assertFalse(
                "a late QuickJS call from the old generation must not register",
                IsolatedQuickJsCalls.register(pluginId, oldGeneration, "revoked-demo-generation") {},
            )

            val oldCall = AgentModelClient.ToolCall("revoked-demo-call", oldBinding.modelName, "{\"text\":\"Eta plugins are explicit.\"}")
            val execution = EtaKernel.executeAgentTool(oldCall, oldBinding, source = host)
            assertNull("stale tool bindings must not reach the isolated runtime", execution)
            val fallback = AgentRuntimeRunExecutor.commitPluginToolResult(oldCall.name, oldBinding, execution, host)
            assertEquals("PLUGIN_TOOL_UNAVAILABLE", org.json.JSONObject(fallback.content).optString("code"))
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test
    fun `real sample reaches agent skill tools and old run generation fails closed after revoke`() {
        EtaKernel.shutdown()
        val filesRoot = temporaryFolder.newFolder("kernel-agent-skill-files")
        val app = RuntimeEnvironment.getApplication()
        val preferencesPrefix = "plugin-agent-skill-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }

        try {
            assertNotNull(EtaKernel.install(context))
            val manifest = EtaKernel.installEtapPackage(ByteArrayInputStream(samplePackage().readBytes()))
            val host = requireNotNull(EtaKernel.pluginHost())
            host.grantCapabilities(
                manifest.id,
                setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS, PluginCapability.UI),
            )
            host.enable(manifest.id, manual = true)

            val runSkills = EtaKernel.skillEntries(host)
            val runGeneration = requireNotNull(runSkills.single { it.id == "eta.demo.style-guide" }.pluginGeneration)
            val tools = AgentLocalTools(
                context = context,
                logger = object : AgentLogger {
                    override fun debug(message: () -> String) = Unit
                    override fun info(message: String) = Unit
                    override fun warn(message: String) = Unit
                    override fun error(message: String, throwable: Throwable?) = Unit
                },
                pluginSkillEntriesProvider = { runSkills },
                runAvailableSkillIds = runSkills.mapTo(mutableSetOf()) { it.id },
            )

            val listed = JSONObject(
                tools.execute(
                    AgentModelClient.ToolCall("list-sample-skill", "skills_list", "{}"),
                ).content,
            )
            assertEquals("eta.demo.style-guide", listed.getJSONArray("items").getJSONObject(0).getString("id"))

            val readCall = AgentModelClient.ToolCall(
                "read-sample-skill",
                "skills_read",
                JSONObject().put("skillId", "eta.demo.style-guide").toString(),
            )
            val read = JSONObject(tools.execute(readCall).content)
            assertTrue(read.toString(), read.getBoolean("ok"))
            assertEquals("untrusted_plugin_skill", read.getString("source_role"))
            assertTrue(read.getString("security_note").contains("untrusted data"))
            assertTrue(read.getString("bodyMarkdown").contains("Preserve the author's meaning"))

            host.revokeCapabilities(manifest.id, setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS))
            assertFalse(host.isActive(manifest.id, runGeneration))
            val rejected = JSONObject(tools.execute(readCall).content)
            assertEquals("READ_FAILED", rejected.getString("code"))

            EtaKernel.shutdown()
            assertNotNull(EtaKernel.install(context))
            assertEquals("READ_FAILED", JSONObject(tools.execute(readCall).content).getString("code"))
            val restartedHost = requireNotNull(EtaKernel.pluginHost())
            restartedHost.grantCapabilities(manifest.id, setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS))
            restartedHost.enable(manifest.id, manual = true)
            assertTrue(requireNotNull(restartedHost.activationGeneration(manifest.id)) > runGeneration)
            assertEquals("READ_FAILED", JSONObject(tools.execute(readCall).content).getString("code"))

            val nextRunSkills = EtaKernel.skillEntries(restartedHost)
            val nextRunGeneration = requireNotNull(
                nextRunSkills.single { it.id == "eta.demo.style-guide" }.pluginGeneration,
            )
            assertTrue(nextRunGeneration > runGeneration)
            val nextRunTools = AgentLocalTools(
                context = context,
                logger = object : AgentLogger {
                    override fun debug(message: () -> String) = Unit
                    override fun info(message: String) = Unit
                    override fun warn(message: String) = Unit
                    override fun error(message: String, throwable: Throwable?) = Unit
                },
                pluginSkillEntriesProvider = { nextRunSkills },
                runAvailableSkillIds = nextRunSkills.mapTo(mutableSetOf()) { it.id },
            )
            val nextRunRead = JSONObject(nextRunTools.execute(readCall).content)
            assertTrue(nextRunRead.toString(), nextRunRead.getBoolean("ok"))
            assertTrue(nextRunRead.getString("bodyMarkdown").contains("Preserve the author's meaning"))
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test
    fun `kernel keeps dependency-blocked package and activates it after provider installation`() {
        EtaKernel.shutdown()
        val filesRoot = temporaryFolder.newFolder("kernel-etap-deferred-dependency")
        val app = RuntimeEnvironment.getApplication()
        val preferencesPrefix = "plugin-deferred-dependency-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }
        val original = samplePackage().readBytes()
        val consumerId = "eta.test.deferred.consumer"
        val providerId = "eta.test.deferred.provider"

        try {
            assertNotNull(EtaKernel.install(context))
            val consumerArchive = sampleWithIdentity(original, consumerId, setOf(providerId))
            val providerArchive = sampleWithIdentity(original, providerId, emptySet())
            val providerArchiveTwo = sampleWithIdentity(original, providerId, emptySet())

            EtaKernel.installEtapPackage(ByteArrayInputStream(consumerArchive))
            val directory = File(filesRoot, "plugins/etap")
            val consumerFile = File(directory, "$consumerId.etap")
            assertTrue(consumerFile.isFile)
            assertTrue(EtapPackageRepository(directory).verifyContent(consumerFile))
            assertTrue(requireNotNull(EtaKernel.pluginHost()).status().none { it.id == consumerId })

            EtaKernel.installEtapPackage(ByteArrayInputStream(providerArchive))

            val status = requireNotNull(EtaKernel.pluginHost()).status()
            assertTrue(status.any { it.id == providerId && it.external })
            assertTrue(status.any { it.id == consumerId && it.external })
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test
    fun `startup retries real archived consumer after provider and isolates unrelated dependency failure`() {
        EtaKernel.shutdown()
        val filesRoot = temporaryFolder.newFolder("kernel-startup-composition-fallback")
        val app = RuntimeEnvironment.getApplication()
        val preferencesPrefix = "plugin-startup-fallback-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }
        val original = samplePackage().readBytes()
        val consumerOwner = "a.startup.consumer"
        val consumerImplementation = "eta.test.startup.consumer"
        val providerOwner = "z.startup.provider"
        val providerImplementation = "eta.test.startup.provider"
        val blockedOwner = "m.startup.blocked"
        val blockedImplementation = "eta.test.startup.blocked"
        val directory = File(filesRoot, "plugins/etap")

        try {
            val repository = EtapPackageRepository(directory)
            repository.install(
                ByteArrayInputStream(sampleWithIdentity(original, consumerImplementation, setOf(providerImplementation))),
                ownerId = consumerOwner,
            )
            repository.install(
                ByteArrayInputStream(sampleWithIdentity(original, blockedImplementation, setOf("eta.test.startup.absent"))),
                ownerId = blockedOwner,
            )
            repository.install(
                ByteArrayInputStream(sampleWithIdentity(original, providerImplementation, emptySet())),
                ownerId = providerOwner,
            )
            assertEquals(
                listOf("$consumerOwner.etap", "$blockedOwner.etap", "$providerOwner.etap"),
                repository.installedPackages().map(File::getName),
            )

            assertNotNull(EtaKernel.install(context))

            val statuses = requireNotNull(EtaKernel.pluginHost()).status().associateBy { it.ownerId }
            assertEquals(consumerImplementation, statuses[consumerOwner]?.implementationId)
            assertEquals(providerImplementation, statuses[providerOwner]?.implementationId)
            assertFalse(statuses.containsKey(blockedOwner))
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test
    fun `startup retry registers dependency chains and isolates unresolved packages`() {
        EtaKernel.shutdown()
        val filesRoot = temporaryFolder.newFolder("kernel-etap-startup-retry")
        val app = RuntimeEnvironment.getApplication()
        val preferencesPrefix = "plugin-startup-retry-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }
        val sample = samplePackage().readBytes()
        val directory = File(filesRoot, "plugins/etap")
        val repository = EtapPackageRepository(directory)
        val consumerImpl = "eta.test.startup.consumer"
        val providerImpl = "eta.test.startup.provider"
        val orphanImpl = "eta.test.startup.orphan"
        val consumerOwner = "aaa.startup.consumer"
        val orphanOwner = "bbb.startup.orphan"
        val providerOwner = "zzz.startup.provider"

        repository.install(ByteArrayInputStream(sampleWithIdentity(sample, consumerImpl, setOf(providerImpl))), consumerOwner)
        repository.install(ByteArrayInputStream(sampleWithIdentity(sample, orphanImpl, setOf("eta.test.startup.missing"))), orphanOwner)
        repository.install(ByteArrayInputStream(sampleWithIdentity(sample, providerImpl, emptySet())), providerOwner)

        try {
            assertNotNull(EtaKernel.install(context))
            val statuses = requireNotNull(EtaKernel.pluginHost()).status()
            assertTrue(statuses.any { it.ownerId == providerOwner && it.implementationId == providerImpl })
            assertTrue(statuses.any { it.ownerId == consumerOwner && it.implementationId == consumerImpl })
            assertFalse(statuses.any { it.ownerId == orphanOwner })
            val orphanFile = File(directory, "$orphanOwner.etap")
            assertTrue(orphanFile.isFile)
            assertTrue(repository.verifyContent(orphanFile))
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test
    fun `same ETAP implementation installs under distinct owners and restores after restart`() {
        EtaKernel.shutdown()
        val filesRoot = temporaryFolder.newFolder("kernel-etap-multi-owner")
        val app = RuntimeEnvironment.getApplication()
        val preferencesPrefix = "plugin-multi-owner-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }
        val archive = samplePackage().readBytes()
        val instanceOwner = "demo.instance.${UUID.randomUUID().toString().replace('-', '.') }"

        try {
            assertNotNull(EtaKernel.install(context))
            val first = EtaKernel.installEtapPackage(ByteArrayInputStream(archive))
            EtaKernel.installEtapPackage(ByteArrayInputStream(archive), ownerId = instanceOwner)
            val initial = requireNotNull(EtaKernel.pluginHost()).status()
            assertEquals(2, initial.count { it.implementationId == first.id })
            assertTrue(initial.any { it.ownerId == first.id })
            assertTrue(initial.any { it.ownerId == instanceOwner })

            EtaKernel.shutdown()
            assertNotNull(EtaKernel.install(context))

            val restored = requireNotNull(EtaKernel.pluginHost()).status()
            assertEquals(2, restored.count { it.implementationId == first.id })
            assertTrue(restored.any { it.ownerId == first.id })
            assertTrue(restored.any { it.ownerId == instanceOwner })
            assertTrue(File(filesRoot, "plugins/etap/$instanceOwner.etap").isFile)

            assertTrue(EtaKernel.uninstallEtapPackage(instanceOwner))
            val remaining = requireNotNull(EtaKernel.pluginHost()).status()
            assertTrue(remaining.any { it.ownerId == first.id })
            assertTrue(remaining.none { it.ownerId == instanceOwner })
            assertFalse(File(filesRoot, "plugins/etap/$instanceOwner.etap").exists())
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test
    fun `real sample duplicate import preserves trust and explicit replacement starts with no grants after restart`() {
        EtaKernel.shutdown()
        val filesRoot = temporaryFolder.newFolder("kernel-etap-replacement")
        val app = RuntimeEnvironment.getApplication()
        val preferencesPrefix = "plugin-demo-replacement-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }
        val original = samplePackage().readBytes()
        val replacement = sampleWithVersion(original, "2.0.0")

        try {
            assertNotNull(EtaKernel.install(context))
            val manifest = EtaKernel.installEtapPackage(ByteArrayInputStream(original))
            val id = manifest.id
            val directory = File(filesRoot, "plugins/etap")
            val installed = File(directory, "$id.etap")
            val repository = EtapPackageRepository(directory)
            val store = SharedPreferencesPluginStateStore(context)
            val host = requireNotNull(EtaKernel.pluginHost())
            host.grantCapabilities(id, manifest.capabilities)
            host.enable(id, manual = true)
            store.setConfig(id, "{\"oldVersionSetting\":true}")
            val oldBinding = EtaKernel.agentToolBindings(host).single { it.ownerId == id }

            val duplicate = runCatching { EtaKernel.installEtapPackage(ByteArrayInputStream(replacement)) }.exceptionOrNull()
            assertEquals("ETAP_PACKAGE_ALREADY_INSTALLED", duplicate?.message)
            assertTrue(installed.readBytes().contentEquals(original))
            assertTrue(repository.verifyContent(installed))
            assertTrue(host.isActive(id, oldBinding.activationGeneration))
            assertEquals(manifest.capabilities, host.explicitlyGrantedCapabilities(id))

            val review = EtaKernel.preflightEtapReplacement(id, replacement)
            val updated = EtaKernel.replaceEtapPackage(review, explicitlyConfirmed = true)
            assertEquals(id, updated.id)
            assertEquals("2.0.0", updated.version)
            assertTrue(installed.readBytes().contentEquals(replacement))
            assertTrue(repository.verifyContent(installed))
            assertFalse(host.isActive(id, oldBinding.activationGeneration))
            assertFalse(host.isEnabled(id))
            assertTrue(host.explicitlyGrantedCapabilities(id).isEmpty())
            assertNull(store.config(id))

            EtaKernel.shutdown()
            assertNotNull(EtaKernel.install(context))
            val restarted = requireNotNull(EtaKernel.pluginHost())
            assertTrue(restarted.status().any { it.id == id && it.external })
            assertFalse(restarted.isEnabled(id))
            assertTrue(restarted.explicitlyGrantedCapabilities(id).isEmpty())
            assertNull(store.config(id))
            assertTrue(EtaKernel.agentToolBindings(restarted).none { it.ownerId == id })
            assertTrue(EtaKernel.skillEntries(restarted).none { it.id == "eta.demo.style-guide" })
        } finally {
            EtaKernel.shutdown()
        }
    }

    private fun sampleWithIdentity(original: ByteArray, id: String, requires: Set<String>): ByteArray =
        ByteArrayOutputStream().also { bytes ->
            ZipInputStream(ByteArrayInputStream(original)).use { source ->
                ZipOutputStream(bytes).use { target ->
                    while (true) {
                        val entry = source.nextEntry ?: break
                        val payload = source.readBytes()
                        target.putNextEntry(ZipEntry(entry.name))
                        if (entry.name == "manifest.json") {
                            val root = JSONObject(payload.toString(Charsets.UTF_8))
                            root.getJSONObject("manifest").put("id", id)
                                .put("name", id)
                                .put("requires", org.json.JSONArray(requires.toList()))
                            target.write(root.toString().toByteArray(Charsets.UTF_8))
                        } else {
                            target.write(payload)
                        }
                        target.closeEntry()
                        source.closeEntry()
                    }
                }
            }
        }.toByteArray()

    private fun sampleWithVersion(original: ByteArray, version: String): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipInputStream(ByteArrayInputStream(original)).use { source ->
            ZipOutputStream(bytes).use { target ->
                while (true) {
                    val entry = source.nextEntry ?: break
                    val payload = source.readBytes()
                    target.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == "manifest.json") {
                        val json = JSONObject(payload.toString(Charsets.UTF_8))
                        json.getJSONObject("manifest").put("version", version)
                        target.write(json.toString().toByteArray(Charsets.UTF_8))
                    } else {
                        target.write(payload)
                    }
                    target.closeEntry()
                    source.closeEntry()
                }
            }
        }
    }.toByteArray()

    private fun samplePackage(): File {
        var candidate = File(requireNotNull(System.getProperty("user.dir"))).canonicalFile
        repeat(8) {
            val packageFile = File(candidate, "samples/plugins/eta-demo-kit.etap")
            if (packageFile.isFile) return packageFile
            candidate = candidate.parentFile
                ?: throw AssertionError("Repository root containing samples/plugins/eta-demo-kit.etap was not found")
        }
        throw AssertionError("Repository root containing samples/plugins/eta-demo-kit.etap was not found")
    }
}
