package io.github.mangi.eta.plugin

import java.io.File
import java.io.ByteArrayInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.UUID
import io.github.mangi.eta.data.model.McpTransportKind
import io.github.mangi.eta.kernel.EtaCoreKernel
import io.github.mangi.eta.kernel.EtaMiddlewareOutcome
import io.github.mangi.eta.kernel.EtaMiddlewareStage
import io.github.mangi.eta.agent.scheduler.PluginBackgroundEventBus
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EtapPackageLoaderTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun archive(
        manifestCapabilities: List<String> = listOf(PluginCapability.AGENT_TOOLS),
        defaultEnabled: Boolean = false,
        maxCrashes: Int = 1,
        scriptPath: String = "tools/echo.js",
        script: String = "JSON.stringify(args)",
        schemaName: String = "echo",
        skills: List<JSONObject> = emptyList(),
        skillProviders: List<JSONObject> = emptyList(),
        promptSegments: List<JSONObject> = emptyList(),
        promptPresets: List<JSONObject> = emptyList(),
        uiPages: List<JSONObject> = emptyList(),
        features: List<JSONObject> = emptyList(),
        composerMenu: List<JSONObject> = emptyList(),
        chatSlots: List<JSONObject> = emptyList(),
        webRoutes: List<JSONObject> = emptyList(),
        mcpServers: List<JSONObject> = emptyList(),
        contextSources: List<JSONObject> = emptyList(),
        contextSchemaVersion: Int = 1,
        schedulerTasks: List<JSONObject> = emptyList(),
        backgroundEvents: List<JSONObject> = emptyList(),
        themes: List<JSONObject> = emptyList(),
        startupAnimations: List<JSONObject> = emptyList(),
        settingsSchema: JSONObject? = null,
        extraManifestFields: Map<String, Any> = emptyMap(),
        extraPackageFields: Map<String, Any> = emptyMap(),
        extraEntries: Map<String, String> = emptyMap(),
        assetEntries: Map<String, ByteArray> = emptyMap(),
    ): File {
        val file = temporaryFolder.newFile("test-${UUID.randomUUID()}.etap")
        val manifestJson = JSONObject()
            .put("id", "test.plugin")
            .put("name", "Test")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", defaultEnabled)
            .put("maxCrashes", maxCrashes)
            .put("capabilities", org.json.JSONArray(manifestCapabilities))
        extraManifestFields.forEach { (key, value) -> manifestJson.put(key, value) }
        val packageJson = JSONObject().put("manifest", manifestJson)
        settingsSchema?.let { packageJson.put("settings", it) }
        extraPackageFields.forEach { (key, value) -> packageJson.put(key, value) }
        if (PluginCapability.AGENT_TOOLS in manifestCapabilities) {
            packageJson.put(
                "tools",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("name", "echo")
                        .put(
                            "schema",
                            JSONObject()
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", schemaName)
                                        .put("description", "echo")
                                        .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())),
                                ),
                        )
                        .put("script", scriptPath)
                        .put("risk", PluginToolRisk.READ_ONLY.name),
                ),
            )
        }
        if (skills.isNotEmpty()) packageJson.put("skills", org.json.JSONArray(skills))
        if (skillProviders.isNotEmpty()) packageJson.put("skillProviders", org.json.JSONArray(skillProviders))
        if (promptSegments.isNotEmpty()) packageJson.put("promptSegments", org.json.JSONArray(promptSegments))
        if (promptPresets.isNotEmpty()) packageJson.put("promptPresets", org.json.JSONArray(promptPresets))
        if (uiPages.isNotEmpty()) packageJson.put("uiPages", org.json.JSONArray(uiPages))
        if (features.isNotEmpty()) packageJson.put("features", org.json.JSONArray(features))
        if (composerMenu.isNotEmpty()) packageJson.put("composerMenu", org.json.JSONArray(composerMenu))
        if (chatSlots.isNotEmpty()) packageJson.put("chatSlots", org.json.JSONArray(chatSlots))
        if (webRoutes.isNotEmpty()) packageJson.put("webRoutes", org.json.JSONArray(webRoutes))
        if (themes.isNotEmpty()) packageJson.put("themes", org.json.JSONArray(themes))
        if (startupAnimations.isNotEmpty()) packageJson.put("startupAnimations", org.json.JSONArray(startupAnimations))
        if (mcpServers.isNotEmpty()) packageJson.put("mcpServers", org.json.JSONArray(mcpServers))
        if (contextSources.isNotEmpty()) {
            packageJson.put("context", JSONObject().put("version", contextSchemaVersion).put("sources", org.json.JSONArray(contextSources)))
        }
        if (schedulerTasks.isNotEmpty() || backgroundEvents.isNotEmpty()) {
            val eventPayload = org.json.JSONArray()
            backgroundEvents.forEach { event ->
                eventPayload.put(JSONObject(event.toString()).apply {
                    if (!has("script")) put("script", "events/on-event.js")
                })
            }
            packageJson.put(
                "scheduler",
                JSONObject().put("version", 1)
                    .put("tasks", org.json.JSONArray(schedulerTasks))
                    .put("events", eventPayload),
            )
        }
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(packageJson.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            if (PluginCapability.AGENT_TOOLS in manifestCapabilities) {
                zip.putNextEntry(ZipEntry(scriptPath))
                zip.write(script.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            if (backgroundEvents.isNotEmpty() && extraEntries.keys.none { it == "events/on-event.js" }) {
                zip.putNextEntry(ZipEntry("events/on-event.js"))
                zip.write("void 0".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            extraEntries.forEach { (path, value) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(value.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            assetEntries.forEach { (path, bytes) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file
    }

    private fun pngFixture(color: Int): ByteArray {
        val bitmap = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(color)
            java.io.ByteArrayOutputStream().use { output ->
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun `real etap context package requires explicit grant and becomes unavailable on revoke`() {
        val source = JSONObject().put("sourceId", "policy.ref").put("title", "Policy")
            .put("text", "Static package text")
        val definition = EtapPackageLoader.load(
            archive(manifestCapabilities = listOf(PluginCapability.CONTEXT), contextSources = listOf(source)),
        )
        val store = MemoryPluginStateStore()
        val host = PluginHost(
            store = store,
            grantedCapabilities = setOf(PluginCapability.CONTEXT),
            requireExplicitCapabilityGrants = true,
        )
        host.registerInstalledPackage(definition)

        assertNull(host.findContextSource(definition.manifest.id, "policy.ref"))
        host.grantCapabilities(definition.manifest.id, setOf(PluginCapability.CONTEXT))
        host.enable(definition.manifest.id, manual = true)

        val binding = host.findContextSource(definition.manifest.id, "policy.ref")
        assertNotNull(binding)
        assertEquals("Static package text", binding?.source?.text)
        assertEquals("Static package text", host.withCurrentContextSource(binding!!) { binding.source.text })

        host.revokeCapabilities(definition.manifest.id, setOf(PluginCapability.CONTEXT))

        assertNull(host.findContextSource(definition.manifest.id, "policy.ref"))
        assertNull(host.withCurrentContextSource(binding) { binding.source.text })
        assertFalse(host.isEnabled(definition.manifest.id))
    }

    @Test
    fun `loader accepts static event tasks when scheduler and event declarations agree`() {
        val task = JSONObject()
            .put("taskId", "demo.task")
            .put("name", "Demo task")
            .put("prompt", "Run the demo task")
            .put("eventKey", ScheduledTaskEvents.POWER_CONNECTED)
        val loadedTask = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.SCHEDULER, PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS),
                schedulerTasks = listOf(task),
                backgroundEvents = listOf(JSONObject().put("eventKey", ScheduledTaskEvents.POWER_CONNECTED)),
            ),
        )
        assertEquals(1, loadedTask.schedulerTasks.size)
        assertEquals("demo.task", loadedTask.schedulerTasks.single().taskId)

        val backgroundOnly = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS),
                backgroundEvents = listOf(JSONObject().put("eventKey", ScheduledTaskEvents.POWER_CONNECTED)),
            ),
        )
        assertTrue(backgroundOnly.schedulerTasks.isEmpty())
        assertEquals(1, backgroundOnly.backgroundEvents.size)
    }

    @Test
    fun `real etap background event package subscribes dispatches and is revoked with generation`() {
        val archive = archive(
            manifestCapabilities = listOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS),
            backgroundEvents = listOf(JSONObject().put("eventKey", ScheduledTaskEvents.POWER_CONNECTED)),
        )
        val definition = EtapPackageLoader.load(archive)
        assertEquals(1, definition.backgroundEvents.size)
        val store = MemoryPluginStateStore()
        lateinit var activeHost: PluginHost
        val delivered = CountDownLatch(1)
        val logged = java.util.concurrent.CopyOnWriteArrayList<String>()
        val eventPayloads = java.util.concurrent.CopyOnWriteArrayList<String>()
        val bus = PluginBackgroundEventBus(
            bindingGate = { owner, generation -> activeHost.isCurrentEventBinding(owner, generation) },
            failureHandler = { _, _, failure -> throw AssertionError("unexpected listener failure", failure) },
        )
        activeHost = PluginHost(
            store = store,
            grantedCapabilities = setOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS),
            requireExplicitCapabilityGrants = true,
            pluginBackgroundEventsFactory = { owner, generation, grants, isCurrent ->
                PluginBackgroundEventAccess(owner, generation, grants, isCurrent, bus)
            },
            isolatedScriptExecutor = { _, _, _, argumentsJson, _ ->
                eventPayloads += argumentsJson
                "{}"
            },
            logger = { message ->
                logged += message
                delivered.countDown()
            },
        )
        activeHost.registerInstalledPackage(definition)
        val denied = runCatching { activeHost.enable(definition.manifest.id, manual = true) }.exceptionOrNull()
        assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)
        assertTrue(bus.subscriptionIds(definition.manifest.id, 0L).isEmpty())

        activeHost.grantCapabilities(definition.manifest.id, setOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS))
        activeHost.enable(definition.manifest.id, manual = true)
        val oldGeneration = requireNotNull(activeHost.activationGeneration(definition.manifest.id))
        val subscriptionIds = bus.subscriptionIds(definition.manifest.id, oldGeneration)
        assertEquals(1, subscriptionIds.size)

        bus.dispatch(ScheduledTaskEvents.POWER_CONNECTED, null, 1_000_000L)
        assertTrue("the loaded ETAP declaration must receive a real sanitized host event", delivered.await(5, TimeUnit.SECONDS))
        assertTrue(logged.single().contains("background event ${ScheduledTaskEvents.POWER_CONNECTED}  1000000"))
        val payload = JSONObject(eventPayloads.single())
        assertEquals(3, payload.length())
        assertEquals(ScheduledTaskEvents.POWER_CONNECTED, payload.getString("eventKey"))
        assertTrue(payload.isNull("sourcePackageName"))
        assertEquals(1_000_000L, payload.getLong("timestamp"))

        activeHost.revokeCapabilities(definition.manifest.id, setOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS))
        assertFalse(activeHost.isEnabled(definition.manifest.id))
        assertFalse(activeHost.isCurrentEventBinding(definition.manifest.id, oldGeneration))
        assertTrue(bus.subscriptionIds(definition.manifest.id, oldGeneration).isEmpty())
        bus.dispatch(ScheduledTaskEvents.POWER_CONNECTED, null, 2_000_000L)
        assertEquals(1, logged.size)
    }

    @Test
    fun `loads only bounded version one static context sources with explicit capability`() {
        val caps = listOf(PluginCapability.CONTEXT)
        val valid = JSONObject().put("sourceId", "policy.ref").put("title", "Policy")
            .put("text", "Static package text")
        val loaded = EtapPackageLoader.load(archive(manifestCapabilities = caps, contextSources = listOf(valid)))
        assertEquals(
            listOf(ContextSourceContribution("policy.ref", "Policy", "Static package text")),
            loaded.contextSources,
        )
        assertTrue(runCatching { EtapPackageLoader.validateLoadedPackage(loaded) }.isSuccess)

        val undeclared = archive(contextSources = listOf(valid))
        assertTrue(runCatching { EtapPackageLoader.load(undeclared) }.isFailure)
        val missing = archive(manifestCapabilities = caps)
        assertTrue(runCatching { EtapPackageLoader.load(missing) }.isFailure)
        val unsupportedVersion = archive(
            manifestCapabilities = caps,
            contextSources = listOf(valid),
            contextSchemaVersion = 2,
        )
        assertTrue(runCatching { EtapPackageLoader.load(unsupportedVersion) }.isFailure)
        val unknownField = archive(
            manifestCapabilities = caps,
            contextSources = listOf(JSONObject(valid.toString()).put("url", "https://example.test")),
        )
        assertTrue(runCatching { EtapPackageLoader.load(unknownField) }.isFailure)
        val duplicate = archive(manifestCapabilities = caps, contextSources = listOf(valid, JSONObject(valid.toString())))
        assertTrue(runCatching { EtapPackageLoader.load(duplicate) }.isFailure)
        val oversized = archive(
            manifestCapabilities = caps,
            contextSources = listOf(JSONObject().put("sourceId", "policy.ref").put("title", "Policy")
                .put("text", "x".repeat(ContextSourceContribution.MAX_TEXT_BYTES + 1))),
        )
        assertTrue(runCatching { EtapPackageLoader.load(oversized) }.isFailure)
    }

    @Test
    fun `repository installs validated package atomically and rejects duplicates`() {
        val source = archive()
        val repository = EtapPackageRepository(temporaryFolder.newFolder("installed"))
        val installed = repository.install(ByteArrayInputStream(source.readBytes()))

        assertTrue(installed.file.isFile)
        assertEquals(listOf(installed.file), repository.installedPackages())
        assertTrue(runCatching { repository.install(ByteArrayInputStream(source.readBytes())) }.isFailure)
        assertEquals(1, repository.installedPackages().size)
    }

    @Test
    fun `repository removes package by validated id and treats missing file as already removed`() {
        val source = archive()
        val repository = EtapPackageRepository(temporaryFolder.newFolder("remove-installed"))
        val installed = repository.install(ByteArrayInputStream(source.readBytes()))

        assertTrue(repository.removeById(installed.packageDefinition.manifest.id))
        assertFalse(installed.file.exists())
        assertTrue(repository.installedPackages().isEmpty())
        assertFalse(repository.removeById(installed.packageDefinition.manifest.id))
        assertTrue(runCatching { repository.removeById("../outside") }.isFailure)
    }

    @Test
    fun `repository rejects oversized input without leaving a package`() {
        val repository = EtapPackageRepository(temporaryFolder.newFolder("oversized"))
        val source = object : java.io.InputStream() {
            private var remaining = EtapPackageLoader.MAX_ARCHIVE_BYTES + 1
            override fun read(): Int {
                if (remaining == 0L) return -1
                remaining--
                return 0
            }
        }

        assertTrue(runCatching { repository.install(source) }.isFailure)
        assertTrue(repository.installedPackages().isEmpty())
        assertTrue(temporaryFolder.root.walkTopDown().none { it.name.startsWith(".etap-import-") })
    }

    @Test
    fun `invalid utf8 and mismatched tool schema are rejected`() {
        val mismatchedSchema = archive(schemaName = "not_echo")
        assertTrue(runCatching { EtapPackageLoader.load(mismatchedSchema) }.isFailure)
        val malformedManifest = temporaryFolder.newFile("invalid-${UUID.randomUUID()}.etap")
        ZipOutputStream(FileOutputStream(malformedManifest)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(byteArrayOf(0xc3.toByte(), 0x28))
            zip.closeEntry()
        }
        assertTrue(runCatching { EtapPackageLoader.load(malformedManifest) }.isFailure)
    }

    @Test
    fun `package settings are validated persisted and injected into isolated tools`() {
        val schema = JSONObject()
            .put("version", 1)
            .put("fields", org.json.JSONArray().put(
                JSONObject()
                    .put("key", "uppercase")
                    .put("label", "Uppercase")
                    .put("type", EtapSettingField.TOGGLE)
                    .put("default", "true")
                    .put("required", true),
            ))
        val loaded = EtapPackageLoader.load(archive(settingsSchema = schema))
        val store = MemoryPluginStateStore()
        var arguments = JSONObject()
        val host = PluginHost(
            store = store,
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, argumentsJson, _ ->
                arguments = JSONObject(argumentsJson)
                "{}"
            },
        )
        host.registerInstalledPackage(loaded, imported = true)
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        host.enable(loaded.manifest.id, manual = true)
        val generation = requireNotNull(host.activationGeneration(loaded.manifest.id))

        host.executeIsolatedScript(loaded.manifest.id, generation, "return args.settings.uppercase", "{}")
        assertEquals("true", arguments.getJSONObject("settings").getString("uppercase"))

        host.disable(loaded.manifest.id)
        host.saveEtapSettings(loaded.manifest.id, JSONObject().put("uppercase", "false"))
        assertEquals("false", host.etapSettings(loaded.manifest.id).getString("uppercase"))
        host.enable(loaded.manifest.id, manual = true)
        val nextGeneration = requireNotNull(host.activationGeneration(loaded.manifest.id))
        host.executeIsolatedScript(loaded.manifest.id, nextGeneration, "return args.settings.uppercase", "{}")
        assertEquals("false", arguments.getJSONObject("settings").getString("uppercase"))
    }

    @Test
    fun `theme background and startup animation frames load only from bounded image assets`() {
        val firstFrame = pngFixture(android.graphics.Color.BLUE)
        val secondFrame = pngFixture(android.graphics.Color.RED)
        val theme = JSONObject()
            .put("id", "illustrated")
            .put("label", "Illustrated")
            .put("light", JSONObject().put("primary", "#112233"))
            .put("dark", JSONObject().put("primary", "#AABBCC"))
            .put("backgroundImage", "assets/theme/background.png")
            .put("backgroundAlpha", 0.72)
        val animation = JSONObject()
            .put("id", "sequence")
            .put("label", "Sequence")
            .put("text", "Eta")
            .put("backgroundColor", "#101820")
            .put("foregroundColor", "#FEE715")
            .put("durationMs", 1200)
            .put("fadeInMs", 300)
            .put("scaleFrom", 0.8)
            .put("frameDurationMs", 100)
            .put("frames", org.json.JSONArray().put("assets/startup/one.png").put("assets/startup/two.png"))
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.UI),
                themes = listOf(theme),
                startupAnimations = listOf(animation),
                assetEntries = mapOf(
                    "assets/theme/background.png" to firstFrame,
                    "assets/startup/one.png" to firstFrame,
                    "assets/startup/two.png" to secondFrame,
                ),
            ),
        )
        assertEquals(firstFrame.toList(), loaded.themes.single().backgroundImage!!.toList())
        assertEquals(0.72f, loaded.themes.single().backgroundAlpha)
        assertEquals(2, loaded.startupAnimations.single().frames.size)
        assertEquals(secondFrame.toList(), loaded.startupAnimations.single().frames.last().toList())
        val sharedPath = "assets/startup/shared.png"
        val sharedAsset = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.UI),
                themes = listOf(JSONObject(theme.toString()).put("backgroundImage", sharedPath)),
                startupAnimations = listOf(
                    JSONObject(animation.toString()).put("frames", org.json.JSONArray().put(sharedPath)),
                ),
                assetEntries = mapOf(sharedPath to firstFrame),
            ),
        )
        assertEquals(firstFrame.toList(), sharedAsset.startupAnimations.single().frames.single().toList())

        val missingAsset = runCatching {
            EtapPackageLoader.load(
                archive(manifestCapabilities = listOf(PluginCapability.UI), themes = listOf(theme)),
            )
        }.exceptionOrNull()
        assertTrue(missingAsset?.message.orEmpty().contains("ETAP_THEME_ASSET_MISSING"))

        val invalidImage = runCatching {
            EtapPackageLoader.load(
                archive(
                    manifestCapabilities = listOf(PluginCapability.UI),
                    themes = listOf(theme),
                    assetEntries = mapOf("assets/theme/background.png" to byteArrayOf(1, 2, 3)),
                ),
            )
        }.exceptionOrNull()
        assertTrue(invalidImage?.message.orEmpty().contains("ETAP_THEME_ASSET_INVALID"))

        val escapedPath = runCatching {
            EtapPackageLoader.load(
                archive(
                    manifestCapabilities = listOf(PluginCapability.UI),
                    themes = listOf(JSONObject(theme.toString()).put("backgroundImage", "assets/theme/../outside.png")),
                    assetEntries = mapOf("assets/theme/background.png" to firstFrame),
                ),
            )
        }.exceptionOrNull()
        assertTrue(escapedPath?.message.orEmpty().contains("ETAP_THEME_ASSET_PATH_INVALID"))

        val unreferencedAsset = runCatching {
            EtapPackageLoader.load(
                archive(
                    manifestCapabilities = listOf(PluginCapability.UI),
                    themes = listOf(JSONObject(theme.toString()).apply { remove("backgroundImage") }),
                    assetEntries = mapOf("assets/theme/background.png" to firstFrame),
                ),
            )
        }.exceptionOrNull()
        assertTrue(unreferencedAsset?.message.orEmpty().contains("ETAP_UNREFERENCED_ENTRY"))

        val invalidAlpha = runCatching {
            EtapPackageLoader.load(
                archive(
                    manifestCapabilities = listOf(PluginCapability.UI),
                    themes = listOf(JSONObject(theme.toString()).put("backgroundAlpha", 1.5)),
                    assetEntries = mapOf("assets/theme/background.png" to firstFrame),
                ),
            )
        }.exceptionOrNull()
        assertTrue(invalidAlpha?.message.orEmpty().contains("ETAP_THEME_BACKGROUND_ALPHA_INVALID"))
    }

    @Test
    fun `static theme and startup animation activate without a script runtime and revoke together`() {
        val theme = JSONObject()
            .put("id", "midnight")
            .put("label", "Midnight")
            .put("light", JSONObject().put("primary", "#112233"))
            .put("dark", JSONObject().put("primary", "#AABBCC"))
        val animation = JSONObject()
            .put("id", "welcome")
            .put("label", "Welcome")
            .put("text", "Eta")
            .put("backgroundColor", "#101820")
            .put("foregroundColor", "#FEE715")
            .put("durationMs", 1200)
            .put("fadeInMs", 300)
            .put("scaleFrom", 0.8)
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.UI),
                themes = listOf(theme),
                startupAnimations = listOf(animation),
            ),
        )
        assertEquals(0, loaded.tools.size)
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.UI),
            requireExplicitCapabilityGrants = true,
        )
        host.registerInstalledPackage(loaded, imported = true)
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.UI))
        host.enable(loaded.manifest.id, manual = true)

        assertEquals(1, EtaKernel.themeContributions(host).size)
        assertEquals(1, EtaKernel.startupAnimationContributions(host).size)

        host.revokeCapabilities(loaded.manifest.id, setOf(PluginCapability.UI))
        assertTrue(EtaKernel.themeContributions(host).isEmpty())
        assertTrue(EtaKernel.startupAnimationContributions(host).isEmpty())

        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.UI))
        host.enable(loaded.manifest.id, manual = true)
        host.setSafeMode(true)
        assertTrue(EtaKernel.themeContributions(host).isEmpty())
        assertTrue(EtaKernel.startupAnimationContributions(host).isEmpty())
    }

    @Test
    fun `settings-only package contributes a direct settings entry and disappears when disabled`() {
        val schema = JSONObject()
            .put("version", 1)
            .put("fields", org.json.JSONArray().put(
                JSONObject()
                    .put("key", "mode")
                    .put("label", "Mode")
                    .put("type", EtapSettingField.SELECT)
                    .put("default", "fast")
                    .put("options", org.json.JSONArray().put("fast").put("safe")),
            ))
        val loaded = EtapPackageLoader.load(archive(settingsSchema = schema))
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, _, _ -> "{}" },
        )
        host.registerInstalledPackage(loaded, imported = true)
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        host.enable(loaded.manifest.id, manual = true)

        val entry = EtaKernel.settingsEntries(host).single()
        assertEquals(loaded.manifest.id, entry.id)
        assertEquals(SettingsEntryContribution.Target.PluginSettings, entry.target)

        host.disable(loaded.manifest.id)
        assertTrue(EtaKernel.settingsEntries(host).isEmpty())
    }

    @Test
    fun `secret package settings require capability and are redacted from host snapshot`() {
        val schema = JSONObject()
            .put("version", 1)
            .put("fields", org.json.JSONArray().put(
                JSONObject()
                    .put("key", "token")
                    .put("label", "Token")
                    .put("type", EtapSettingField.SECRET)
                    .put("default", ""),
            ))
        val invalid = archive(settingsSchema = schema)
        assertTrue(runCatching { EtapPackageLoader.load(invalid) }.isFailure)
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.AGENT_TOOLS, PluginCapability.SECRETS),
                settingsSchema = schema,
            ),
        )
        assertTrue(loaded.settingsSchema?.fields?.single()?.secret == true)
    }

    @Test
    fun `secret settings are redacted from host settings and injected only into granted tool calls`() {
        val schema = JSONObject()
            .put("version", 1)
            .put("fields", org.json.JSONArray().put(
                JSONObject()
                    .put("key", "token")
                    .put("label", "Token")
                    .put("type", EtapSettingField.SECRET)
                    .put("default", ""),
            ))
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.AGENT_TOOLS, PluginCapability.SECRETS),
                settingsSchema = schema,
            ),
        )
        val secretStore = MemoryEtapPluginSecretStore()
        val stateStore = MemoryPluginStateStore()
        var callArguments = JSONObject()
        val host = PluginHost(
            store = stateStore,
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SECRETS),
            requireExplicitCapabilityGrants = true,
            secretStore = secretStore,
            isolatedScriptExecutor = { _, _, _, argumentsJson, _ ->
                callArguments = JSONObject(argumentsJson)
                "{}"
            },
        )
        host.registerInstalledPackage(loaded, imported = true)
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        host.saveEtapSettings(loaded.manifest.id, JSONObject().put("token", "top-secret-value"))
        assertFalse(host.etapSettings(loaded.manifest.id).has("token"))
        assertFalse(requireNotNull(stateStore.config(loaded.manifest.id)).contains("top-secret-value"))
        val denied = runCatching { host.enable(loaded.manifest.id, manual = true) }.exceptionOrNull()
        assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)

        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.SECRETS))
        host.enable(loaded.manifest.id, manual = true)
        val generation = requireNotNull(host.activationGeneration(loaded.manifest.id))
        host.executeIsolatedScript(loaded.manifest.id, generation, "return args.settings.token", "{}")
        assertEquals("top-secret-value", callArguments.getJSONObject("settings").getString("token"))
    }

    @Test
    fun `valid package registers isolated tool contribution`() {
        val loaded = EtapPackageLoader.load(archive())
        val store = MemoryPluginStateStore()
        val host = PluginHost(
            store = store,
            grantedCapabilities = PluginCapability.all,
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, _, _ -> "{\"ok\":true}" },
        )

        host.registerInstalledPackage(loaded, imported = true)
        val report = host.startAll()

        assertTrue(report.failed.isEmpty())
        assertTrue(report.enabled.isEmpty())
        assertEquals(PluginHost.PluginState.REGISTERED, host.status().single().state)
        assertTrue(host.status().single().external)
        assertTrue(runCatching { host.enable("test.plugin", manual = true) }.isFailure)
        assertTrue(host.explicitlyGrantedCapabilities("test.plugin").isEmpty())
        host.grantCapabilities("test.plugin", setOf(PluginCapability.AGENT_TOOLS))
        host.enable("test.plugin", manual = true)
        assertEquals(PluginHost.PluginState.ENABLED, host.status().single().state)
        assertEquals(PluginToolRisk.READ_ONLY, host.extensions(ExtensionPoints.AGENT_TOOLS).single().risk)
        assertEquals("JSON.stringify(args)", host.extensions(ExtensionPoints.AGENT_TOOLS).single().isolatedScript)
    }

    @Test
    fun `skills-only package loads inert skill data and requires explicit grant`() {
        val skill = JSONObject()
            .put("id", "demo.guide")
            .put("name", "Demo Guide")
            .put("description", "A packaged instruction")
            .put("instructions", "Follow the packaged instructions.")
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.SKILLS),
                skills = listOf(skill),
            ),
        )
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.SKILLS),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, _, _ -> "{}" },
        )

        host.registerInstalledPackage(loaded, imported = true)
        host.startAll()
        val denied = runCatching { host.enable("test.plugin", manual = true) }.exceptionOrNull()
        assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)
        assertTrue(host.extensions(ExtensionPoints.SKILLS).isEmpty())

        host.grantCapabilities("test.plugin", setOf(PluginCapability.SKILLS))
        host.enable("test.plugin", manual = true)
        assertEquals(listOf("demo.guide"), host.extensions(ExtensionPoints.SKILLS).map { it.id })
        host.disable("test.plugin")
        assertTrue("disabling the owner must remove its skill contribution", host.extensions(ExtensionPoints.SKILLS).isEmpty())
    }

    @Test
    fun `dynamic skill provider lists and reads skills only while authorized and active`() {
        val provider = JSONObject()
            .put("id", "repo")
            .put("listScript", "hooks/list.js")
            .put("readScript", "hooks/read.js")
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.SKILLS),
                skillProviders = listOf(provider),
                extraEntries = mapOf(
                    "hooks/list.js" to "LIST",
                    "hooks/read.js" to "READ",
                ),
            ),
        )
        assertEquals(1, loaded.skillProviders.size)
        assertEquals("repo", loaded.skillProviders.single().id)

        var listed = false
        var readId = ""
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.SKILLS),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, script, argumentsJson, _ ->
                when (script) {
                    "LIST" -> {
                        listed = true
                        assertEquals("list", JSONObject(argumentsJson).getString("action"))
                        JSONObject().put(
                            "skills",
                            org.json.JSONArray().put(
                                JSONObject()
                                    .put("id", "release")
                                    .put("name", "Release Notes")
                                    .put("description", "Team release checklist")
                                    .put("hasReferences", true),
                            ),
                        ).toString()
                    }
                    "READ" -> {
                        val args = JSONObject(argumentsJson)
                        assertEquals("read", args.getString("action"))
                        readId = args.getString("id")
                        JSONObject()
                            .put("body", "# Release\nFollow the checklist.")
                            .put("references", org.json.JSONArray().put("refs/checklist.md"))
                            .toString()
                    }
                    else -> "{}"
                }
            },
        )
        host.registerInstalledPackage(loaded, imported = true)
        host.startAll()
        val denied = runCatching { host.enable("test.plugin", manual = true) }.exceptionOrNull()
        assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)
        assertFalse(listed)

        host.grantCapabilities("test.plugin", setOf(PluginCapability.SKILLS))
        host.enable("test.plugin", manual = true)
        val entries = EtaKernel.skillEntries(host)
        assertEquals(1, entries.size)
        val entry = entries.single()
        assertEquals("repo.release", entry.id)
        assertEquals("repo", entry.pluginProviderId)
        assertEquals("Release Notes", entry.name)
        assertTrue(entry.hasReferences)
        val resolved = EtaKernel.pluginSkill(entry, "dynamic provider test", source = host)
        assertEquals("# Release\nFollow the checklist.", resolved?.bodyMarkdown)
        assertEquals(listOf("refs/checklist.md"), resolved?.loadedReferences)
        assertEquals("Release Notes", resolved?.frontmatter?.get("name"))
        assertEquals("repo.release", readId)

        host.disable("test.plugin")
        assertTrue(EtaKernel.skillEntries(host).isEmpty())
        assertNull(EtaKernel.pluginSkill(entry, "after disable", source = host))
    }

    @Test
    fun `external prompt segments require explicit grant and disappear on disable`() {
        val prompt = JSONObject()
            .put("id", "guide")
            .put("text", "Keep answers concise.")
            .put("priority", 25)
            .put("realTasksOnly", true)
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.PROMPT),
                promptSegments = listOf(prompt),
            ),
        )
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.PROMPT),
            requireExplicitCapabilityGrants = true,
        )
        host.registerInstalledPackage(loaded, imported = true)
        host.startAll()

        val denied = runCatching { host.enable("test.plugin", manual = true) }.exceptionOrNull()
        assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)
        host.grantCapabilities("test.plugin", setOf(PluginCapability.PROMPT))
        host.enable("test.plugin", manual = true)
        assertEquals("Keep answers concise.", io.github.mangi.eta.agent.model.AgentPluginPolicyAccess
            .promptSegments(roleplay = false, source = host).single().segment.text)
        assertTrue(io.github.mangi.eta.agent.model.AgentPluginPolicyAccess
            .promptSegments(roleplay = true, source = host).isEmpty())

        host.disable("test.plugin")
        assertTrue(io.github.mangi.eta.agent.model.AgentPluginPolicyAccess
            .promptSegments(roleplay = false, source = host).isEmpty())
    }

    @Test
    fun `external agent presets require explicit grant and disappear on disable`() {
        val preset = JSONObject()
            .put("id", "creator-plus")
            .put("name", "Creator Plus")
            .put("description", "Focused plugin authoring mode.")
            .put("order", 20)
            .put("terminalTools", true)
            .put("browserTools", true)
            .put("deviceDirectTools", false)
            .put("promptGuidance", "Focus on plugin authoring.")
            .put("systemPrompt", "Complete override prompt.")
            .put("promptOverrides", JSONObject().put("core", "Override core.").put("terminal", "Override terminal."))
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.AGENT_PRESETS),
                extraManifestFields = mapOf("runtime" to "V8"),
                extraPackageFields = mapOf(
                    "agentPresets" to org.json.JSONArray().put(preset),
                ),
            ),
        )
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_PRESETS),
            requireExplicitCapabilityGrants = true,
        )
        host.registerInstalledPackage(loaded, imported = true)
        host.startAll()

        // 提供 Agent 预设的外部插件在注册时自动补齐授权，避免预设静默缺失。
        assertTrue(PluginCapability.AGENT_PRESETS in host.grantedCapabilities("test.plugin"))
        host.enable("test.plugin", manual = true)
        val active = EtaKernel.agentPresetContributions(host).single()
        assertEquals("test.plugin", active.first)
        assertEquals("creator-plus", active.second.id)
        assertEquals("Creator Plus", active.second.name)
        assertEquals(true, active.second.terminalTools)
        assertEquals(false, active.second.deviceDirectTools)
        assertEquals("Complete override prompt.", active.second.systemPrompt)
        assertEquals("Override core.", active.second.promptOverrides["core"])
        assertEquals("Override terminal.", active.second.promptOverrides["terminal"])
        host.disable("test.plugin")
        assertTrue(EtaKernel.agentPresetContributions(host).isEmpty())
    }

    @Test
    fun `external prompt presets require explicit grant and disappear on disable`() {
        val preset = JSONObject()
            .put("id", "factory-persona")
            .put("text", "A precise industrial design assistant.")
            .put("priority", 10)
            .put("replaceSystemPrompt", true)
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.PROMPT_OVERRIDE),
                promptPresets = listOf(preset),
            ),
        )
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.PROMPT_OVERRIDE),
            requireExplicitCapabilityGrants = true,
        )
        host.registerInstalledPackage(loaded, imported = true)
        host.startAll()

        val denied = runCatching { host.enable("test.plugin", manual = true) }.exceptionOrNull()
        assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)
        host.grantCapabilities("test.plugin", setOf(PluginCapability.PROMPT_OVERRIDE))
        host.enable("test.plugin", manual = true)
        assertEquals(
            "A precise industrial design assistant.",
            io.github.mangi.eta.agent.model.AgentPluginPolicyAccess
                .promptPreset(roleplay = false, source = host)?.preset?.text,
        )
        assertTrue(io.github.mangi.eta.agent.model.AgentPluginPolicyAccess
            .promptPreset(roleplay = false, source = host)?.preset?.replaceSystemPrompt == true)
        host.disable("test.plugin")
        assertEquals(null, io.github.mangi.eta.agent.model.AgentPluginPolicyAccess.promptPreset(false, host))
    }

    @Test
    fun `external prompt descriptors reject contradictory modes and oversized text`() {
        val contradictory = JSONObject()
            .put("id", "guide")
            .put("text", "text")
            .put("roleplayOnly", true)
            .put("realTasksOnly", true)
        assertTrue(runCatching {
            EtapPackageLoader.load(archive(
                manifestCapabilities = listOf(PluginCapability.PROMPT),
                promptSegments = listOf(contradictory),
            ))
        }.isFailure)

        val oversized = JSONObject().put("id", "guide").put("text", "x".repeat(EtapPackageLoader.MAX_PROMPT_TEXT_LENGTH + 1))
        assertTrue(runCatching {
            EtapPackageLoader.load(archive(
                manifestCapabilities = listOf(PluginCapability.PROMPT),
                promptSegments = listOf(oversized),
            ))
        }.isFailure)
    }

    @Test
    fun `network alone cannot authorize tool access and unrelated sensitive capabilities remain denied`() {
        val networkOnly = archive(manifestCapabilities = listOf(PluginCapability.NETWORK))
        val unrelatedSensitive = archive(
            manifestCapabilities = listOf(PluginCapability.AGENT_TOOLS, PluginCapability.TERMINAL),
        )
        assertTrue(runCatching { EtapPackageLoader.load(networkOnly) }.exceptionOrNull()?.message.orEmpty()
            .contains("ETAP_NETWORK_CAPABILITY_PAIR_INVALID"))
        assertTrue(runCatching { EtapPackageLoader.load(unrelatedSensitive) }.exceptionOrNull()?.message.orEmpty()
            .contains("ETAP_TOOL_CAPABILITY_PAYLOAD_MISMATCH"))
    }

    @Test
    fun `mcp package requires both grants is discovered with owner binding and is revoked on disable`() {
        val server = JSONObject().put("id", "demo.remote").put("name", "Demo MCP")
            .put("url", "https://mcp.example.com/rpc")
        val packageDefinition = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.MCP, PluginCapability.NETWORK),
                mcpServers = listOf(server),
            ),
        )
        val store = MemoryPluginStateStore()
        val host = PluginHost(
            store = store,
            grantedCapabilities = setOf(PluginCapability.MCP, PluginCapability.NETWORK),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, _, _ -> "{}" },
        )
        host.registerInstalledPackage(packageDefinition, imported = true)
        host.startAll()
        assertTrue(EtaKernel.pluginMcpServers(host).isEmpty())
        assertEquals(PluginHost.PluginState.REGISTERED, host.status().single().state)
        assertEquals("CAPABILITY_DENIED", (runCatching { host.enable("test.plugin", manual = true) }
            .exceptionOrNull() as? PluginException)?.code)

        host.grantCapabilities("test.plugin", setOf(PluginCapability.MCP, PluginCapability.NETWORK))
        host.enable("test.plugin", manual = true)
        val binding = EtaKernel.pluginMcpServers(host).single()
        assertEquals("test.plugin", binding.ownerId)
        assertEquals(requireNotNull(host.activationGeneration("test.plugin")), binding.activationGeneration)
        assertEquals("https://mcp.example.com/rpc", binding.setting.url)
        assertEquals(McpTransportKind.HTTP, binding.setting.transport)
        assertTrue(EtaKernel.isPluginMcpBindingActive(binding))
        var closedClients = 0
        assertTrue(EtaKernel.registerPluginMcpClient(binding, AutoCloseable { closedClients++ }) != null)

        host.disable("test.plugin")

        assertEquals(1, closedClients)
        assertFalse(EtaKernel.isPluginMcpBindingActive(binding))
        assertTrue(EtaKernel.pluginMcpServers(host).isEmpty())
    }

    @Test
    fun `loaded mcp package revalidates server key transport and credentials`() {
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.MCP, PluginCapability.NETWORK),
                mcpServers = listOf(
                    JSONObject().put("id", "demo.remote").put("name", "Demo MCP")
                        .put("url", "https://mcp.example.com/rpc"),
                ),
            ),
        )
        loaded.mcpServers.single().definitionJson.put("id", "different.server")
        val mismatch = runCatching { EtapPackageLoader.validateLoadedPackage(loaded) }.exceptionOrNull()
        assertEquals("ETAP_MCP_DEFINITION_INVALID", mismatch?.message)

        val mutations = listOf<(JSONObject) -> Unit>(
            { it.remove("url") },
            { it.put("id", 7) },
            { it.put("enabled", "true") },
            { it.put("url", JSONObject()) },
            { it.put("transport", "stdio") },
            { it.put("authorizationType", "bearer") },
            { it.put("customHeaderNames", org.json.JSONArray().put("Authorization")) },
            { it.put("urlKeyParam", "token") },
        )
        mutations.forEach { mutate ->
            val loaded = EtapPackageLoader.load(
                archive(
                    manifestCapabilities = listOf(PluginCapability.MCP, PluginCapability.NETWORK),
                    mcpServers = listOf(
                        JSONObject().put("id", "demo.remote").put("name", "Demo MCP")
                            .put("url", "https://mcp.example.com/rpc"),
                    ),
                ),
            )
            mutate(loaded.mcpServers.single().definitionJson)
            val host = PluginHost(store = MemoryPluginStateStore())
            val failure = runCatching { host.registerInstalledPackage(loaded) }.exceptionOrNull()
            assertTrue("mutated MCP definition should be rejected", failure != null)
        }
    }

    @Test
    fun `mcp package rejects credentials unsafe urls and undeclared transport fields`() {
        val badServers = listOf(
            JSONObject().put("id", "demo.remote").put("name", "bad"),
            JSONObject().put("id", "demo.remote").put("name", "bad").put("url", 42),
            JSONObject().put("id", "demo.remote").put("name", "bad").put("url", "http://mcp.example.com/rpc"),
            JSONObject().put("id", "demo.remote").put("name", "bad").put("url", "https://user:secret@mcp.example.com/rpc"),
            JSONObject().put("id", "demo.remote").put("name", "bad").put("url", "https://localhost/rpc"),
            JSONObject().put("id", "demo.remote").put("name", "bad").put("url", "https://mcp.example.com/rpc")
                .put("transport", "stdio"),
        )
        badServers.forEach { server ->
            val result = runCatching {
                EtapPackageLoader.load(archive(
                    manifestCapabilities = listOf(PluginCapability.MCP, PluginCapability.NETWORK),
                    mcpServers = listOf(server),
                ))
            }
            assertTrue("unsafe server should be rejected: $server", result.isFailure)
        }
    }

    @Test
    fun `declarative package loads and contributes host rendered page and static feature`() {
        val page = JSONObject()
            .put("id", "demo.page")
            .put("title", "Demo page")
            .put(
                "spec",
                JSONObject().put(
                    "version", 1,
                ).put(
                    "sections",
                    org.json.JSONArray()
                        .put(JSONObject().put("kind", "text").put("text", "Hello from package"))
                        .put(JSONObject().put("kind", "button").put("label", "Run").put("feature", "demo.show")),
                ),
            )
        val feature = JSONObject()
            .put("id", "demo.show")
            .put("title", "Show response")
            .put("description", "Static response")
            .put("response", "Package response")
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.UI),
                uiPages = listOf(page),
                features = listOf(feature),
            ),
        )
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = emptySet(),
            requireExplicitCapabilityGrants = true,
        )

        host.registerInstalledPackage(loaded, imported = true)

        assertTrue(host.canGrantCapability("test.plugin", PluginCapability.UI))
        assertTrue(host.extensions(ExtensionPoints.UI_PAGES).isEmpty())
        assertTrue(EtaKernel.uiPages(host).isEmpty())
        val denied = runCatching { host.enable("test.plugin", manual = true) }.exceptionOrNull()
        assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)
        host.grantCapabilities("test.plugin", setOf(PluginCapability.UI))
        host.enable("test.plugin", manual = true)
        assertEquals(listOf("demo.page"), host.extensions(ExtensionPoints.UI_PAGES).map { it.id })
        assertEquals(listOf("demo.page"), EtaKernel.settingsEntries(host).map { it.id })
        assertEquals(listOf("demo.show"), host.extensions(ExtensionPoints.FEATURES).map { it.id })
        assertEquals("Package response", EtaKernel.runFeature("demo.show", host)?.message)
        host.revokeCapabilities("test.plugin", setOf(PluginCapability.UI))
        assertTrue(EtaKernel.uiPages(host).isEmpty())
        assertTrue(EtaKernel.settingsEntries(host).isEmpty())
        assertTrue(EtaKernel.features(host).isEmpty())
        assertNull(EtaKernel.runFeature("demo.show", host))

        host.grantCapabilities("test.plugin", setOf(PluginCapability.UI))
        host.enable("test.plugin", manual = true)
        host.disable("test.plugin")
        assertTrue(EtaKernel.uiPages(host).isEmpty())
        assertTrue(EtaKernel.features(host).isEmpty())
        assertNull(EtaKernel.runFeature("demo.show", host))

        host.grantCapabilities("test.plugin", setOf(PluginCapability.UI))
        host.enable("test.plugin", manual = true)
        assertEquals(listOf("demo.page"), EtaKernel.uiPages(host).map { it.id })
        host.setSafeMode(true)
        assertTrue(EtaKernel.uiPages(host).isEmpty())
        assertTrue(EtaKernel.features(host).isEmpty())
        assertNull(EtaKernel.runFeature("demo.show", host))
    }

    @Test
    fun `composer menu items load by section only after UI grant and run their feature`() {
        val feature = JSONObject()
            .put("id", "demo.open")
            .put("title", "Open entry")
            .put("description", "Runs from the composer menu")
            .put("response", "Composer menu outcome")
        val menuItem = JSONObject()
            .put("id", "demo.context")
            .put("section", "context")
            .put("title", "Demo capability")
            .put("summary", "Contributed by plugin")
            .put("icon", "sparkles")
            .put("featureId", "demo.open")
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.UI),
                features = listOf(feature),
                composerMenu = listOf(menuItem),
                extraManifestFields = mapOf("runtime" to "V8"),
            ),
        )
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = emptySet(),
            requireExplicitCapabilityGrants = true,
        )

        host.registerInstalledPackage(loaded, imported = true)
        assertTrue(host.canGrantCapability("test.plugin", PluginCapability.UI))
        assertTrue(EtaKernel.composerMenuContributions(host).isEmpty())
        val denied = runCatching { host.enable("test.plugin", manual = true) }.exceptionOrNull()
        assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)

        host.grantCapabilities("test.plugin", setOf(PluginCapability.UI))
        host.enable("test.plugin", manual = true)
        val contributions = EtaKernel.composerMenuContributions(host)
        assertEquals(listOf("demo.context"), contributions.map { it.second.id })
        assertEquals(ComposerMenuContribution.Section.CONTEXT, contributions.single().second.section)
        assertEquals("demo.open", contributions.single().second.featureId)
        assertEquals("Composer menu outcome", EtaKernel.runFeature("demo.open", host)?.message)

        host.disable("test.plugin")
        assertTrue(EtaKernel.composerMenuContributions(host).isEmpty())
    }

    @Test
    fun `chat slot package loads only after UI grant and exposes declarative nodes`() {
        val feature = JSONObject()
            .put("id", "demo.show")
            .put("title", "Show response")
            .put("response", "Package response")
        val slot = JSONObject()
            .put("id", "plan.capsule")
            .put("slot", "chat.top")
            .put("priority", 12)
            .put(
                "nodes",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("type", "row")
                        .put(
                            "children",
                            org.json.JSONArray()
                                .put(JSONObject().put("type", "text").put("text", "计划进行中").put("style", "label"))
                                .put(
                                    JSONObject()
                                        .put("type", "button")
                                        .put("label", "查看")
                                        .put("feature", "demo.show"),
                                ),
                        ),
                ),
            )
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.UI),
                features = listOf(feature),
                chatSlots = listOf(slot),
            ),
        )
        assertEquals(1, loaded.chatSlots.size)
        assertEquals("chat.top", loaded.chatSlots.single().slotId)
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = emptySet(),
            requireExplicitCapabilityGrants = true,
        )
        host.registerInstalledPackage(loaded, imported = true)
        assertTrue(host.extensions(ExtensionPoints.CHAT_SLOTS).isEmpty())
        val denied = runCatching { host.enable("test.plugin", manual = true) }.exceptionOrNull()
        assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)

        host.grantCapabilities("test.plugin", setOf(PluginCapability.UI))
        host.enable("test.plugin", manual = true)
        val active = host.activeExtensionsWithOwner(ExtensionPoints.CHAT_SLOTS)
        assertEquals(1, active.size)
        assertEquals("test.plugin", active.single().first)
        assertEquals("demo.show", (active.single().second.nodes.single() as io.github.mangi.eta.kernel.EtaUiNode.Row)
            .children.filterIsInstance<io.github.mangi.eta.kernel.EtaUiNode.Button>()
            .single().actionId)

        host.revokeCapabilities("test.plugin", setOf(PluginCapability.UI))
        assertTrue(host.extensions(ExtensionPoints.CHAT_SLOTS).isEmpty())
    }

    @Test
    fun `middleware package registers handler and revokes on disable`() {
        val middleware = JSONObject()
            .put("id", "tool.guard")
            .put("stage", "before_tool")
            .put("priority", 20)
            .put("script", "hooks/guard.js")
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.AGENT_HOOKS),
                extraPackageFields = mapOf("middleware" to org.json.JSONArray().put(middleware)),
                extraEntries = mapOf("hooks/guard.js" to "script"),
            ),
        )
        assertEquals(1, loaded.middleware.size)
        assertEquals(EtaMiddlewareStage.BEFORE_TOOL, loaded.middleware.single().stage)
        assertEquals(20, loaded.middleware.single().priority)

        var captured = ""
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_HOOKS),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, argumentsJson, _ ->
                captured = argumentsJson
                JSONObject().put("decision", "deny").put("code", "BLOCKED").put("message", "blocked by plugin").toString()
            },
        )
        host.registerInstalledPackage(loaded, imported = true)
        host.grantCapabilities("test.plugin", setOf(PluginCapability.AGENT_HOOKS))
        try {
            host.enable("test.plugin", manual = true)
            val denied = EtaCoreKernel.middleware.run(
                stage = EtaMiddlewareStage.BEFORE_TOOL,
                executionId = "run-1",
                payloadJson = """{"tool":"echo","arguments":{}}""",
            )
            assertTrue(denied.outcome is EtaMiddlewareOutcome.Deny)
            assertEquals("BLOCKED", (denied.outcome as EtaMiddlewareOutcome.Deny).code)
            assertEquals("before_tool", JSONObject(captured).getJSONObject("_etaMiddleware").getString("stage"))
            assertEquals("test.plugin", EtaCoreKernel.middleware.snapshot(EtaMiddlewareStage.BEFORE_TOOL).single().ownerId)
        } finally {
            host.disable("test.plugin")
        }
        val afterDisable = EtaCoreKernel.middleware.run(
            stage = EtaMiddlewareStage.BEFORE_TOOL,
            executionId = "run-2",
            payloadJson = """{"tool":"echo","arguments":{}}""",
        )
        assertTrue(afterDisable.outcome is EtaMiddlewareOutcome.Continue)
        assertEquals(0, afterDisable.handlersRun)
    }

    @Test
    fun `message slots accept role and id targeting and reject invalid role`() {
        val slot = JSONObject()
            .put("id", "demo.footer")
            .put("slot", "chat.message.footer")
            .put("messageRole", "assistant")
            .put("messageId", "msg-42")
            .put(
                "nodes",
                org.json.JSONArray().put(JSONObject().put("type", "text").put("text", "trace")),
            )
        val loaded = EtapPackageLoader.load(
            archive(manifestCapabilities = listOf(PluginCapability.UI), chatSlots = listOf(slot)),
        )
        assertEquals("assistant", loaded.chatSlots.single().messageRole)
        assertEquals("msg-42", loaded.chatSlots.single().messageId)

        val bad = JSONObject(slot.toString()).put("messageRole", "admin")
        val error = runCatching {
            EtapPackageLoader.load(
                archive(manifestCapabilities = listOf(PluginCapability.UI), chatSlots = listOf(bad)),
            )
        }.exceptionOrNull()
        assertEquals("ETAP_CHAT_SLOT_MESSAGE_ROLE_INVALID", error?.message)
    }

    @Test
    fun `chat slot package rejects unsafe URL and unknown feature references`() {
        val feature = JSONObject().put("id", "demo.show").put("title", "Show").put("response", "ok")
        val unsafe = JSONObject()
            .put("id", "bad.capsule")
            .put("slot", "chat.top")
            .put(
                "nodes",
                org.json.JSONArray().put(
                    JSONObject().put("type", "image").put("url", "http://192.168.1.9/a.png"),
                ),
            )
        val unsafeError = runCatching {
            EtapPackageLoader.load(
                archive(
                    manifestCapabilities = listOf(PluginCapability.UI),
                    features = listOf(feature),
                    chatSlots = listOf(unsafe),
                ),
            )
        }.exceptionOrNull()
        assertEquals("UI_URL_SCHEME_INVALID", unsafeError?.message)

        val unknownFeature = JSONObject()
            .put("id", "bad.button")
            .put("slot", "chat.top")
            .put(
                "nodes",
                org.json.JSONArray().put(
                    JSONObject().put("type", "button").put("label", "运行").put("feature", "demo.missing"),
                ),
            )
        val featureError = runCatching {
            EtapPackageLoader.load(
                archive(
                    manifestCapabilities = listOf(PluginCapability.UI),
                    features = listOf(feature),
                    chatSlots = listOf(unknownFeature),
                ),
            )
        }.exceptionOrNull()
        assertEquals("ETAP_CHAT_SLOT_FEATURE_REFERENCE_INVALID", featureError?.message)
    }

    @Test
    fun `declarative UI package fails closed for invalid section and oversized text`() {
        val unknownSection = JSONObject()
            .put("id", "demo.page")
            .put("title", "Demo")
            .put("spec", JSONObject().put("version", 1).put("sections", org.json.JSONArray().put(JSONObject().put("kind", "webview"))))
        val oversizedText = JSONObject()
            .put("id", "demo.page")
            .put("title", "Demo")
            .put(
                "spec",
                JSONObject().put(
                    "version", 1,
                ).put(
                    "sections",
                    org.json.JSONArray().put(
                        JSONObject().put("kind", "text").put("text", "x".repeat(EtapPackageLoader.MAX_UI_TEXT_LENGTH + 1)),
                    ),
                ),
            )
        for (page in listOf(unknownSection, oversizedText)) {
            val file = archive(
                manifestCapabilities = listOf(PluginCapability.UI),
                uiPages = listOf(page),
            )
            assertTrue(runCatching { EtapPackageLoader.load(file) }.isFailure)
        }
    }

    @Test
    fun `versioned UI AST accepts add replace wrap for declared host slot`() {
        val page = JSONObject()
            .put("id", "demo.page")
            .put("title", "Demo")
            .put("spec", JSONObject().put("version", 1)
                .put("sections", org.json.JSONArray().put(JSONObject().put("kind", "text").put("key", "base").put("text", "base")))
                .put("slotOperations", org.json.JSONArray()
                    .put(JSONObject().put("slotId", "page.body").put("operation", "add").put("key", "added").put("text", "added"))
                    .put(JSONObject().put("slotId", "page.body").put("operation", "replace").put("key", "replaced").put("targetKey", "base").put("text", "replaced"))
                    .put(JSONObject().put("slotId", "page.body").put("operation", "wrap").put("key", "wrapped").put("targetKey", "replaced").put("text", "wrapper"))))
        val loaded = EtapPackageLoader.load(archive(
            manifestCapabilities = listOf(PluginCapability.UI),
            uiPages = listOf(page),
        ))
        val resolved = loaded.uiPages.single().resolvedSections()
        assertEquals(1, loaded.uiPages.single().spec.getInt("version"))
        assertEquals(3, loaded.uiPages.single().spec.getJSONArray("slotOperations").length())
        assertEquals(listOf("wrapped", "added"), resolved.map { it.optString("key") })
        assertEquals("wrapper", resolved[0].optString("text"))
        assertEquals("replaced", resolved[0].getJSONArray("children").getJSONObject(0).optString("text"))
        assertEquals("added", resolved[1].optString("text"))
    }

    @Test
    fun `versioned UI AST rejects unknown slot duplicate keys and unsupported version`() {
        val cases = listOf(
            JSONObject().put("slotId", "unknown.slot").put("operation", "add").put("key", "key.one").put("text", "x"),
            JSONObject().put("slotId", "page.body").put("operation", "add").put("key", "same.key").put("text", "x"),
        )
        val duplicate = JSONObject().put("slotId", "page.body").put("operation", "wrap").put("key", "same.key").put("text", "y")
        for (ops in listOf(org.json.JSONArray().put(cases[0]), org.json.JSONArray().put(cases[1]).put(duplicate))) {
            val page = JSONObject().put("id", "demo.page").put("title", "Demo")
                .put("spec", JSONObject().put("version", 1).put("slotOperations", ops))
            assertTrue(runCatching { EtapPackageLoader.load(archive(
                manifestCapabilities = listOf(PluginCapability.UI), uiPages = listOf(page),
            )) }.isFailure)
        }
        val unsupported = JSONObject().put("id", "demo.page").put("title", "Demo")
            .put("spec", JSONObject().put("version", 2).put("sections", org.json.JSONArray().put(JSONObject().put("kind", "text").put("text", "x"))))
        assertTrue(runCatching { EtapPackageLoader.load(archive(
            manifestCapabilities = listOf(PluginCapability.UI), uiPages = listOf(unsupported),
        )) }.isFailure)

        val malformedSections = JSONObject().put("id", "demo.page").put("title", "Demo")
            .put("spec", JSONObject().put("version", 1).put("sections", JSONObject().put("kind", "text")))
        assertTrue(runCatching { EtapPackageLoader.load(archive(
            manifestCapabilities = listOf(PluginCapability.UI), uiPages = listOf(malformedSections),
        )) }.exceptionOrNull()?.message.orEmpty().contains("ETAP_UI_SECTIONS_INVALID"))

        val missingTarget = JSONObject().put("id", "demo.page").put("title", "Demo")
            .put("spec", JSONObject().put("version", 1)
                .put("sections", org.json.JSONArray().put(JSONObject().put("kind", "text").put("text", "base")))
                .put("slotOperations", org.json.JSONArray().put(
                    JSONObject().put("slotId", "page.body").put("operation", "replace")
                        .put("key", "replacement").put("targetKey", "missing").put("text", "x"),
                )))
        assertTrue(runCatching { EtapPackageLoader.load(archive(
            manifestCapabilities = listOf(PluginCapability.UI), uiPages = listOf(missingTarget),
        )) }.exceptionOrNull()?.message.orEmpty().contains("ETAP_UI_SLOT_TARGET_INVALID"))
    }

    @Test
    fun `package rejects unsupported publisher and signature declarations`() {
        val unsupportedDeclarations = listOf(
            "publisher" to JSONObject().put("id", "example.publisher"),
            "publisherId" to "example.publisher",
            "signature" to JSONObject().put("value", "opaque"),
            "signingKeyId" to "key-1",
            "trustRoot" to "root-1",
            "trustMetadata" to JSONObject().put("verified", true),
            "key_id" to "key-1",
            "revocation" to JSONObject().put("status", "active"),
        )

        unsupportedDeclarations.forEach { (key, value) ->
            val packageLevelFailure = runCatching {
                EtapPackageLoader.load(archive(extraPackageFields = mapOf(key to value)))
            }.exceptionOrNull()
            assertTrue("package field $key must be rejected", packageLevelFailure is IllegalArgumentException)
            assertEquals("ETAP_TRUST_METADATA_UNSUPPORTED", packageLevelFailure?.message)

            val manifestLevelFailure = runCatching {
                EtapPackageLoader.load(archive(extraManifestFields = mapOf(key to value)))
            }.exceptionOrNull()
            assertTrue("manifest field $key must be rejected", manifestLevelFailure is IllegalArgumentException)
            assertEquals("ETAP_TRUST_METADATA_UNSUPPORTED", manifestLevelFailure?.message)
        }
    }

    @Test
    fun `declarative page cannot reference an absent feature`() {
        val page = JSONObject()
            .put("id", "demo.page")
            .put("title", "Demo page")
            .put(
                "spec",
                JSONObject().put(
                    "version", 1,
                ).put(
                    "sections",
                    org.json.JSONArray().put(JSONObject().put("kind", "button").put("feature", "demo.missing")),
                ),
            )
        val failure = runCatching {
            EtapPackageLoader.load(
                archive(manifestCapabilities = listOf(PluginCapability.UI), uiPages = listOf(page)),
            )
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure!!.message.orEmpty().contains("ETAP_UI_FEATURE_REFERENCE_INVALID"))
    }

    @Test
    fun `package cannot weaken automatic crash disable threshold`() {
        val file = archive(maxCrashes = 3)
        assertEquals("ETAP_CRASH_THRESHOLD_INVALID", runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()?.message)
    }

    @Test
    fun `package cannot be enabled by its manifest`() {
        val file = archive(defaultEnabled = true)

        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure!!.message.orEmpty().contains("ETAP_DEFAULT_ENABLED_FORBIDDEN"))
    }

    @Test
    fun `package rejects path traversal and unreferenced files`() {
        val traversal = archive(scriptPath = "tools/../../outside.js")
        val unreferenced = archive(extraEntries = mapOf("tools/other.js" to "1"))

        assertTrue(runCatching { EtapPackageLoader.load(traversal) }.isFailure)
        val failure = runCatching { EtapPackageLoader.load(unreferenced) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure!!.message.orEmpty().contains("ETAP_UNREFERENCED_ENTRY"))
    }

    @Test
    fun `package rejects expanded script exceeding per entry limit`() {
        val file = archive(script = "x".repeat(EtapPackageLoader.MAX_SCRIPT_BYTES + 1))

        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure!!.message.orEmpty().contains("ETAP_ENTRY_TOO_LARGE"))
    }

    @Test
    fun `package entry paths are restricted to manifest and tool scripts`() {
        val file = archive(extraEntries = mapOf("classes.dex" to "not allowed"))

        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure!!.message.orEmpty().contains("ETAP_ENTRY_PATH_INVALID"))
    }
    @Test
    fun `web route package serves responses through gateway and revokes on disable`() {
        val route = JSONObject()
            .put("id", "api.echo")
            .put("method", "POST")
            .put("path", "/api/echo")
            .put("script", "hooks/route.js")
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = listOf(PluginCapability.UI),
                webRoutes = listOf(route),
                extraEntries = mapOf("hooks/route.js" to "script"),
            ),
        )
        assertEquals(1, loaded.webRoutes.size)
        assertEquals("api/echo", loaded.webRoutes.single().path)

        var captured = ""
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = emptySet(),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, argumentsJson, _ ->
                captured = argumentsJson
                JSONObject()
                    .put("status", 201)
                    .put("contentType", "application/json")
                    .put("headers", JSONObject().put("x-plugin", "ok"))
                    .put("body", JSONObject().put("pong", true))
                    .toString()
            },
        )
        host.registerInstalledPackage(loaded, imported = true)
        host.grantCapabilities("test.plugin", setOf(PluginCapability.UI))
        host.enable("test.plugin", manual = true)
        try {
            val response = EtaPluginWebGateway.handle(
                host,
                EtaPluginWebGateway.Request(
                    method = "POST",
                    target = "/plugins/test.plugin/api/echo?x=1",
                    headers = mapOf("Content-Type" to "text/plain", "X-Ignored" to "no"),
                    body = "hello".toByteArray(),
                ),
            )
            assertNotNull(response)
            assertEquals(201, response!!.status)
            assertEquals("application/json", response.contentType)
            assertEquals("ok", response.headers["x-plugin"])
            assertEquals("nosniff", response.headers["x-content-type-options"])
            assertEquals("{\"pong\":true}", response.body)

            val payload = JSONObject(captured)
            assertEquals("POST", payload.getString("method"))
            assertEquals("x=1", payload.getString("query"))
            assertEquals("hello", payload.getString("body"))
            assertEquals("text/plain", payload.getJSONObject("headers").getString("content-type"))
            assertFalse(payload.getJSONObject("headers").has("x-ignored"))

            val wrongMethod = EtaPluginWebGateway.handle(
                host,
                EtaPluginWebGateway.Request("GET", "/plugins/test.plugin/api/echo", emptyMap(), ByteArray(0)),
            )
            assertEquals(405, wrongMethod!!.status)
            assertEquals("POST", wrongMethod.headers["allow"])

            val missing = EtaPluginWebGateway.handle(
                host,
                EtaPluginWebGateway.Request("POST", "/plugins/test.plugin/not-found", emptyMap(), ByteArray(0)),
            )
            assertEquals(404, missing!!.status)
        } finally {
            host.disable("test.plugin")
        }
        val disabled = EtaPluginWebGateway.handle(
            host,
            EtaPluginWebGateway.Request("POST", "/plugins/test.plugin/api/echo", emptyMap(), ByteArray(0)),
        )
        assertEquals(404, disabled!!.status)

        val withoutUi = runCatching {
            EtapPackageLoader.load(
                archive(
                    manifestCapabilities = listOf(PluginCapability.AGENT_TOOLS),
                    webRoutes = listOf(route),
                    extraEntries = mapOf("hooks/route.js" to "script"),
                ),
            )
        }.exceptionOrNull()
        assertTrue(withoutUi is IllegalArgumentException)
        assertTrue(withoutUi!!.message.orEmpty().contains("ETAP_UI_PAYLOAD_INVALID"))
    }

    @Test
    fun `web route response parser rejects unsafe headers and oversized bodies`() {
        assertTrue(runCatching {
            EtaPluginWebGateway.parseResponse("""{"status":200,"headers":{"set-cookie":"a=b"}}""")
        }.isFailure)
        assertTrue(runCatching {
            EtaPluginWebGateway.parseResponse("""{"status":200,"headers":{"x-note":"bad\r\nvalue"}}""")
        }.isFailure)
        assertTrue(runCatching {
            EtaPluginWebGateway.parseResponse("""{"status":200,"body":"${"a".repeat(EtaPluginWebGateway.MAX_RESPONSE_BODY + 1)}"}""")
        }.isFailure)

        val parsed = EtaPluginWebGateway.parseResponse("""{"status":204,"headers":{"x-trace":"t1"}}""")
        assertEquals(204, parsed.status)
        assertEquals("", parsed.body)
        assertEquals("nosniff", parsed.headers["x-content-type-options"])
        assertEquals("t1", parsed.headers["x-trace"])
    }


    @Test
    fun `agent preset payload auto declares capability without manifest declaration`() {
        val preset = JSONObject()
            .put("id", "auto-mode")
            .put("name", "自动预设")
            .put("description", "仅声明载荷也应出现在预设面板。")
            .put("order", 30)
        val loaded = EtapPackageLoader.load(
            archive(
                manifestCapabilities = emptyList(),
                extraPackageFields = mapOf("agentPresets" to org.json.JSONArray().put(preset)),
            ),
        )
        assertTrue(PluginCapability.AGENT_PRESETS in loaded.manifest.capabilities)
        assertEquals(1, loaded.agentPresets.size)
        assertEquals("自动预设", loaded.agentPresets.single().name)
    }
}
