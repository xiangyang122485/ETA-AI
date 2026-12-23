package io.github.mangi.eta.plugin

import android.content.Context
import android.content.ContextWrapper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PluginUninstallTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun loadedPackage(id: String = "test.uninstall"): LoadedEtapPackage = LoadedEtapPackage(
        manifest = PluginManifest(
            id = id,
            name = id,
            version = "1.0.0",
            runtime = PluginRuntime.JS,
            defaultEnabled = false,
            capabilities = setOf(PluginCapability.AGENT_TOOLS),
        ),
        tools = listOf(
            EtapToolDefinition(
                name = "echo",
                schema = JSONObject(
                    """{"type":"function","function":{"name":"echo","description":"echo","parameters":{"type":"object","properties":{}}}}""",
                ),
                script = "JSON.stringify(args)",
                risk = PluginToolRisk.READ_ONLY,
            ),
        ),
    )

    private fun host(store: MemoryPluginStateStore) = PluginHost(
        store = store,
        grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS),
        requireExplicitCapabilityGrants = true,
        isolatedScriptExecutor = { _, _, _, _, _ -> "{\"ok\":true}" },
    )

    private fun packageArchive(id: String, script: String = "JSON.stringify(args)"): ByteArray {
        val manifest = """{"manifest":{"id":"$id","name":"$id","version":"1.0.0","runtime":"JS","defaultEnabled":false,"capabilities":["${PluginCapability.AGENT_TOOLS}"]},"tools":[{"name":"echo","schema":{"type":"function","function":{"name":"echo","description":"echo","parameters":{"type":"object","properties":{}}}},"script":"tools/echo.js","risk":"READ_ONLY"}]}"""
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("tools/echo.js"))
                zip.write(script.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }.toByteArray()
    }

    @Test
    fun `replaced same id payload fails the content pin before registration and old grants are not applied`() {
        EtaKernel.shutdown()
        val root = temporaryFolder.newFolder("kernel-pin-tamper")
        val app = RuntimeEnvironment.getApplication()
        val statePreferencesName = "plugin-pin-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$statePreferencesName-$name", mode)
        }

        try {
            EtaKernel.install(context)
            EtaKernel.installEtapPackage(ByteArrayInputStream(packageArchive("test.uninstall")))
            val pluginHost = EtaKernel.pluginHost()!!
            pluginHost.grantCapabilities("test.uninstall", setOf(PluginCapability.AGENT_TOOLS))
            SharedPreferencesPluginStateStore(context).setConfig("test.uninstall", JSONObject().put("old", true).toString())
            pluginHost.enable("test.uninstall", manual = true)
            assertTrue(pluginHost.status().any { it.id == "test.uninstall" && it.external })
            val packageDirectory = File(root, "plugins/etap")
            val packageFile = File(packageDirectory, "test.uninstall.etap")
            val pinFile = File(packageDirectory, "test.uninstall.etap.sha256")
            assertTrue(packageFile.isFile)
            assertTrue(pinFile.isFile)
            EtaKernel.shutdown()

            // Same id and a still valid manifest, but different payload bytes on disk.
            val tampered = packageArchive("test.uninstall", script = "JSON.stringify({tampered: true})")
            packageFile.writeBytes(tampered)

            EtaKernel.install(context)

            val restarted = EtaKernel.pluginHost()!!
            assertFalse(restarted.status().any { it.id == "test.uninstall" })
            assertFalse(EtaKernel.isPluginEnabled("test.uninstall"))
            assertTrue("rejected package must not carry grants into a registered entry", restarted.grantedCapabilities("test.uninstall").isEmpty())
            assertNull(SharedPreferencesPluginStateStore(context).config("test.uninstall"))
            assertTrue(restarted.extensions(ExtensionPoints.AGENT_TOOLS).isEmpty())
            assertFalse(packageFile.exists())
            val rejected = File(packageDirectory, "test.uninstall.etap.rejected")
            assertTrue(rejected.isFile)
            assertTrue(rejected.readBytes().contentEquals(tampered))
            assertFalse("rejected bytes must not keep their pin", pinFile.exists())

            // The rejected bytes left the active path, so a clean reinstall of the same id works.
            assertEquals(
                "test.uninstall",
                EtaKernel.installEtapPackage(ByteArrayInputStream(packageArchive("test.uninstall"))).id,
            )
            assertTrue(packageFile.isFile)
            assertTrue(pinFile.isFile)
            assertTrue(restarted.status().any { it.id == "test.uninstall" && it.external })
            assertFalse("reinstall must not auto-enable the plugin", EtaKernel.isPluginEnabled("test.uninstall"))
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test
    fun `startup recovers interrupted replacement but refuses registration and grants`() {
        EtaKernel.shutdown()
        val root = temporaryFolder.newFolder("kernel-replacement-interrupted")
        val app = RuntimeEnvironment.getApplication()
        val statePreferencesName = "plugin-replace-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$statePreferencesName-$name", mode)
        }
        val packageDirectory = File(root, "plugins/etap")

        try {
            EtaKernel.install(context)
            EtaKernel.installEtapPackage(ByteArrayInputStream(packageArchive("test.uninstall")))
            val host = EtaKernel.pluginHost()!!
            host.grantCapabilities("test.uninstall", setOf(PluginCapability.AGENT_TOOLS))
            SharedPreferencesPluginStateStore(context).setConfig("test.uninstall", "{\"old\":true}")
            EtaKernel.shutdown()

            val packageFile = File(packageDirectory, "test.uninstall.etap")
            val pinFile = File(packageDirectory, "test.uninstall.etap.sha256")
            assertTrue(packageFile.renameTo(File(packageDirectory, "test.uninstall.etap.replace-backup")))
            assertTrue(pinFile.renameTo(File(packageDirectory, "test.uninstall.etap.sha256.replace-backup")))
            File(packageDirectory, "test.uninstall.replace-in-progress").writeText("test.uninstall", Charsets.US_ASCII)

            EtaKernel.install(context)

            val restarted = EtaKernel.pluginHost()!!
            assertFalse(restarted.status().any { it.id == "test.uninstall" })
            assertTrue(restarted.grantedCapabilities("test.uninstall").isEmpty())
            assertNull(SharedPreferencesPluginStateStore(context).config("test.uninstall"))
            assertFalse(restarted.isEnabled("test.uninstall"))
            assertTrue(packageFile.isFile)
            assertTrue(pinFile.isFile)
            assertTrue(EtapPackageRepository(packageDirectory).verifyContent(packageFile))
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test
    fun `uninstall removes enabled external entry state and package then restart does not load it`() {
        EtaKernel.shutdown()
        val root = temporaryFolder.newFolder("kernel-files")
        val app = RuntimeEnvironment.getApplication()
        val statePreferencesName = "plugin-uninstall-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$statePreferencesName-$name", mode)
        }

        try {
            EtaKernel.install(context)
            EtaKernel.installEtapPackage(ByteArrayInputStream(packageArchive("test.uninstall")))
            val pluginHost = EtaKernel.pluginHost()!!
            pluginHost.grantCapabilities("test.uninstall", setOf(PluginCapability.AGENT_TOOLS))
            pluginHost.enable("test.uninstall", manual = true)
            assertTrue(pluginHost.status().any { it.id == "test.uninstall" && it.external })
            assertTrue(File(root, "plugins/etap/test.uninstall.etap").isFile)

            assertTrue(EtaKernel.uninstallEtapPackage("test.uninstall"))

            assertFalse(File(root, "plugins/etap/test.uninstall.etap").exists())
            assertFalse(pluginHost.status().any { it.id == "test.uninstall" })
            assertTrue(pluginHost.extensions(ExtensionPoints.AGENT_TOOLS).isEmpty())
            assertFalse(EtaKernel.uninstallEtapPackage("test.uninstall"))

            EtaKernel.shutdown()
            EtaKernel.install(context)
            assertFalse(EtaKernel.pluginHost()!!.status().any { it.id == "test.uninstall" })
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test
    fun `uninstall failure restores package state but leaves plugin safely disabled`() {
        val store = MemoryPluginStateStore()
        val host = host(store)
        val loaded = loadedPackage()
        host.registerInstalledPackage(loaded, imported = true)
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        host.enable(loaded.manifest.id, manual = true)
        store.setConfig(loaded.manifest.id, "{\"setting\":1}")
        store.setCrashCount(loaded.manifest.id, 2)
        store.setLastCrash("another.plugin: retained diagnostic")
        val generationBefore = store.activationGeneration(loaded.manifest.id)
        val packageDirectory = temporaryFolder.newFolder("delete-failure-packages")
        val repository = EtapPackageRepository(packageDirectory)
        val undeletablePackage = File(packageDirectory, "${loaded.manifest.id}.etap")
        assertTrue(undeletablePackage.mkdir())
        File(undeletablePackage, "keep.bin").writeText("still installed")

        val failure = runCatching {
            host.uninstallExternalPackage(loaded.manifest.id) {
                repository.removeById(loaded.manifest.id)
            }
        }.exceptionOrNull()

        assertNotNull(failure)
        assertTrue(undeletablePackage.isDirectory)
        assertTrue(File(undeletablePackage, "keep.bin").isFile)
        val status = host.status().single()
        assertEquals(loaded.manifest.id, status.id)
        assertEquals(PluginHost.PluginState.DISABLED, status.state)
        assertFalse(host.isEnabled(loaded.manifest.id))
        assertTrue(host.extensions(ExtensionPoints.AGENT_TOOLS).isEmpty())
        assertEquals(setOf(PluginCapability.AGENT_TOOLS), host.explicitlyGrantedCapabilities(loaded.manifest.id))
        assertEquals("{\"setting\":1}", store.config(loaded.manifest.id))
        assertEquals(2, store.crashCount(loaded.manifest.id))
        assertFalse(store.isEnabled(loaded.manifest.id, true))
        assertFalse(store.activationResumable(loaded.manifest.id))
        assertEquals("another.plugin: retained diagnostic", store.lastCrash())
        assertTrue(store.activationGeneration(loaded.manifest.id) > generationBefore)
    }

    @Test
    fun `uninstall revokes the active isolated script generation`() {
        val store = MemoryPluginStateStore()
        val host = host(store)
        val loaded = loadedPackage()
        host.registerInstalledPackage(loaded, imported = true)
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        host.enable(loaded.manifest.id, manual = true)
        val generation = host.status().single().let { store.activationGeneration(it.id) }
        var cancelled = 0
        var closed = 0
        assertTrue(IsolatedQuickJsCalls.register(loaded.manifest.id, generation, "uninstall-call") { cancelled++ })
        assertNotNull(
            host.registerOwnedResource(
                loaded.manifest.id,
                generation,
                setOf(PluginCapability.AGENT_TOOLS),
                AutoCloseable { closed++ },
            ),
        )

        host.uninstallExternalPackage(loaded.manifest.id) {}

        assertEquals(1, cancelled)
        assertEquals(1, closed)
        assertFalse(IsolatedQuickJsCalls.register(loaded.manifest.id, generation, "late-call") { cancelled++ })
        assertFalse(host.status().any { it.id == loaded.manifest.id })
    }

    @Test
    fun `successful uninstall can register same id again without stale grants`() {
        val store = MemoryPluginStateStore()
        val host = host(store)
        val loaded = loadedPackage()
        host.registerInstalledPackage(loaded, imported = true)
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        host.enable(loaded.manifest.id, manual = true)
        store.setConfig(loaded.manifest.id, "{\"saved\":true}")
        store.setCrashCount(loaded.manifest.id, 4)
        val generationBefore = store.activationGeneration(loaded.manifest.id)
        var removed = false

        assertEquals(
            PluginHost.ExternalPackageUninstallResult.UNINSTALLED,
            host.uninstallExternalPackage(loaded.manifest.id) { removed = true },
        )
        assertTrue(removed)
        assertFalse(host.status().any { it.id == loaded.manifest.id })

        host.registerInstalledPackage(loaded, imported = false)
        assertEquals(PluginHost.PluginState.REGISTERED, host.status().single().state)
        assertTrue(host.explicitlyGrantedCapabilities(loaded.manifest.id).isEmpty())
        assertNull(store.config(loaded.manifest.id))
        assertEquals(0, store.crashCount(loaded.manifest.id))
        assertTrue(store.activationGeneration(loaded.manifest.id) > generationBefore)
    }

    @Test
    fun `replacement registers new package disabled and clears previous grants`() {
        val store = MemoryPluginStateStore()
        val host = host(store)
        val original = loadedPackage()
        host.registerInstalledPackage(original, imported = true)
        store.setConfig(original.manifest.id, "{\"oldVersion\":true}")
        host.grantCapabilities(original.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        host.enable(original.manifest.id, manual = true)
        val updated = original.copy(
            manifest = original.manifest.copy(version = "2.0.0"),
            tools = original.tools.map { it.copy(script = "JSON.stringify({updated:true})") },
        )

        host.replaceExternalPackage(updated)

        val status = host.status().single()
        assertEquals(PluginHost.PluginState.DISABLED, status.state)
        assertFalse(host.isEnabled(original.manifest.id))
        assertTrue(host.explicitlyGrantedCapabilities(original.manifest.id).isEmpty())
        assertNull(store.config(original.manifest.id))
        assertTrue(host.extensions(ExtensionPoints.AGENT_TOOLS).isEmpty())
    }

    @Test
    fun `replacement validation failure keeps previous entry disabled without restoring config or grants`() {
        val store = MemoryPluginStateStore()
        val host = host(store)
        val original = loadedPackage()
        host.registerInstalledPackage(original, imported = true)
        store.setConfig(original.manifest.id, "{\"oldVersion\":true}")
        host.grantCapabilities(original.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        host.enable(original.manifest.id, manual = true)
        val invalid = original.copy(manifest = original.manifest.copy(capabilities = emptySet()))

        val failure = runCatching { host.replaceExternalPackage(invalid) }.exceptionOrNull()

        assertNotNull(failure)
        assertEquals(original.manifest.id, host.status().single().id)
        assertEquals(PluginHost.PluginState.DISABLED, host.status().single().state)
        assertFalse(host.isEnabled(original.manifest.id))
        assertTrue(host.explicitlyGrantedCapabilities(original.manifest.id).isEmpty())
        assertNull(store.config(original.manifest.id))
        assertTrue(host.extensions(ExtensionPoints.AGENT_TOOLS).isEmpty())
    }

    @Test
    fun `unresolved replacement rejects enable grant and registration without restoring old state`() {
        val store = MemoryPluginStateStore()
        val host = host(store)
        val loaded = loadedPackage()
        host.registerInstalledPackage(loaded, imported = true)
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        store.setConfig(loaded.manifest.id, "{\"secret\":true}")

        host.beginExternalReplacement(loaded.manifest.id)
        host.markExternalReplacementUncertain(loaded.manifest.id)

        assertNull(store.config(loaded.manifest.id))
        assertTrue(host.explicitlyGrantedCapabilities(loaded.manifest.id).isEmpty())
        assertEquals("ETAP_REPLACEMENT_RECOVERY_REQUIRED", runCatching {
            host.enable(loaded.manifest.id, manual = true)
        }.exceptionOrNull()?.let { (it as PluginException).code })
        assertEquals("ETAP_REPLACEMENT_RECOVERY_REQUIRED", runCatching {
            host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        }.exceptionOrNull()?.let { (it as PluginException).code })
        assertEquals("ETAP_REPLACEMENT_RECOVERY_REQUIRED", runCatching {
            host.registerInstalledPackage(loaded)
        }.exceptionOrNull()?.let { (it as PluginException).code })
        assertTrue(host.status().none { it.id == loaded.manifest.id })
    }

    @Test
    fun `unknown and builtin plugins cannot be removed`() {
        val store = MemoryPluginStateStore()
        val host = host(store)
        assertEquals(
            PluginHost.ExternalPackageUninstallResult.NOT_INSTALLED,
            host.uninstallExternalPackage("missing.plugin") { error("must not remove") },
        )
        host.register(
            PluginManifest(
                id = "builtin.plugin",
                name = "Builtin",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                capabilities = emptySet(),
            ),
            object : EtaPlugin {},
        )
        val failure = runCatching {
            host.uninstallExternalPackage("builtin.plugin") { error("must not remove") }
        }.exceptionOrNull()
        assertEquals("PLUGIN_NOT_EXTERNAL", (failure as PluginException).code)
    }

    @Test
    fun `state store cleanup and restore preserve generations and global diagnostics`() {
        val store = MemoryPluginStateStore()
        store.setEnabled("state.owner", true)
        store.setCrashCount("state.owner", 3)
        store.setConfig("state.owner", "{\"x\":1}")
        store.setGrantedCapabilities("state.owner", setOf(PluginCapability.AGENT_TOOLS))
        val generation = store.beginActivation("state.owner", resumePersistedProfileLease = false)
        store.completeActivation("state.owner")
        store.setLastCrash("other.owner: untouched")
        store.setSafeMode(true)
        val snapshot = store.snapshotPluginState("state.owner")
        val profileGeneration = store.profileGeneration("state.owner")

        store.clearPluginState("state.owner")
        assertEquals(PluginStateSnapshot(null, null, null, null, null), store.snapshotPluginState("state.owner"))
        assertEquals(generation, store.activationGeneration("state.owner"))
        assertEquals(profileGeneration, store.profileGeneration("state.owner"))
        assertTrue(store.safeMode())
        assertEquals("other.owner: untouched", store.lastCrash())

        store.restorePluginState("state.owner", snapshot)
        assertEquals(snapshot, store.snapshotPluginState("state.owner"))
    }

    @Test
    fun `shared preferences clear removes only per-plugin keys and restore preserves global state`() {
        val application = RuntimeEnvironment.getApplication()
        val preferencesName = "plugin-uninstall-state-${UUID.randomUUID()}"
        val context = object : ContextWrapper(application) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                application.getSharedPreferences(preferencesName, mode)
        }
        val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
        val store = SharedPreferencesPluginStateStore(context)
        val id = "state.owner"
        store.setEnabled(id, true)
        store.setCrashCount(id, 4)
        store.setConfig(id, "{\"x\":2}")
        store.setGrantedCapabilities(id, setOf(PluginCapability.AGENT_TOOLS))
        store.beginActivation(id, resumePersistedProfileLease = false)
        store.completeActivation(id)
        store.setSafeMode(true)
        store.setLastCrash("unrelated.plugin: keep")
        val snapshot = store.snapshotPluginState(id)
        val activationGeneration = store.activationGeneration(id)
        val profileGeneration = store.profileGeneration(id)

        store.clearPluginState(id)

        listOf("enabled_", "crashes_", "config_", "granted_capabilities_", "activation_resumable_")
            .forEach { prefix -> assertFalse(preferences.contains(prefix + id)) }
        assertTrue(preferences.contains("activation_generation_$id"))
        assertTrue(preferences.contains("profile_generation_$id"))
        assertEquals(activationGeneration, store.activationGeneration(id))
        assertEquals(profileGeneration, store.profileGeneration(id))
        assertTrue(store.safeMode())
        assertEquals("unrelated.plugin: keep", store.lastCrash())

        store.restorePluginState(id, snapshot)
        assertEquals(snapshot, store.snapshotPluginState(id))
    }
}
