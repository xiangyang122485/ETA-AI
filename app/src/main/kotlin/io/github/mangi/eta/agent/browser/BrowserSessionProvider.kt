package io.github.mangi.eta.agent.browser

import android.content.Context
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginCrashGuard
import io.github.mangi.eta.plugin.PluginHost
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/** A provider may adapt the host-owned, tool-scoped browser session; it never receives a View or WebView. */
internal fun interface BrowserSessionProvider {
    fun createSession(hostSession: BrowserToolSession): BrowserProviderSession
}

/** One provider session is created per Agent run and must release provider-owned work in [close]. */
internal interface BrowserProviderSession : BrowserToolSession, AutoCloseable {
    override fun close()
}

/** The immutable registration facts shared by provider creation, resource ownership, and lease checks. */
internal data class BrowserSessionRegistrationPlan(
    val capability: String,
    val ownerId: String,
    val instanceId: String,
    val generation: Long,
    val runId: String,
    val sessionKey: String,
)

/** Selects a currently authorized provider and ties its session to the plugin activation. */
internal object BrowserSessionAccess {
    fun acquire(
        hostSession: BrowserToolSession,
        runId: String,
        source: PluginHost? = EtaKernel.pluginHost(),
    ): BrowserToolSessionLease {
        checkBrowserThreadCancellation()
        val activeHost = source ?: return BrowserToolSessionLease(hostSession, null, null)
        val selected = synchronized(activeHost) {
            activeHost.activeExtensionsWithOwner(ExtensionPoints.BROWSER_SESSION_PROVIDERS)
                .firstNotNullOfOrNull { (ownerId, contribution) ->
                    val generation = activeHost.activationGeneration(ownerId) ?: return@firstNotNullOfOrNull null
                    ProviderBinding(activeHost, ownerId, generation, contribution)
                }
        } ?: return BrowserToolSessionLease(hostSession, null, null)
        if (!selected.isActive()) return BrowserToolSessionLease(hostSession, null, null)

        val plan = selected.registrationPlan(hostSession, runId)
        val providerSession = try {
            PluginCrashGuard.run(plan.ownerId) { selected.contribution.provider.createSession(hostSession) }
        } catch (failure: Throwable) {
            checkBrowserThreadCancellation(failure)
            if (failure is AgentRunCancelledException || failure is CancellationException) throw failure
            selected.recordFailure(failure)
            return BrowserToolSessionLease(hostSession, null, null)
        }
        if (providerSession === hostSession) {
            checkBrowserThreadCancellation()
            selected.recordFailure(IllegalStateException("browser provider must return an owned session"))
            return BrowserToolSessionLease(hostSession, null, null)
        }

        val lease = BrowserToolSessionLease(hostSession, selected, plan, providerSession)
        if (Thread.currentThread().isInterrupted) {
            lease.close()
            throw AgentRunCancelledException()
        }
        val resourceLease = activeHost.registerOwnedResource(
            ownerId = plan.ownerId,
            generation = plan.generation,
            capabilities = setOf(plan.capability),
            resource = lease,
        ) ?: run {
            // registerOwnedResource closes the resource on rejection, but close is idempotent;
            // explicitly close here as well so every failed registration releases the provider session.
            lease.close()
            return BrowserToolSessionLease(hostSession, null, null)
        }
        lease.attachResourceLease(resourceLease)
        if (!selected.isActive()) {
            lease.close()
            return BrowserToolSessionLease(hostSession, null, null)
        }
        return lease
    }

    internal data class ProviderBinding(
        val host: PluginHost,
        val ownerId: String,
        val generation: Long,
        val contribution: io.github.mangi.eta.plugin.BrowserSessionProviderContribution,
    ) {
        fun isActive(): Boolean = synchronized(host) {
            !host.safeModeActive && PluginCapability.AGENT_TOOLS in host.grantedCapabilities(ownerId) &&
                host.isActiveContribution(ownerId, generation, ExtensionPoints.BROWSER_SESSION_PROVIDERS, contribution)
        }

        fun registrationPlan(hostSession: BrowserToolSession, runId: String) = BrowserSessionRegistrationPlan(
            capability = PluginCapability.AGENT_TOOLS,
            ownerId = ownerId,
            instanceId = contribution.id,
            generation = generation,
            runId = runId,
            sessionKey = hostSession.sessionKey,
        )

        fun recordFailure(failure: Throwable) = synchronized(host) {
            if (isActive()) host.recordCrash(ownerId, generation, failure)
        }

    }
}

/** Revocation closes the provider resource, interrupts the current run, and rejects any late result. */
internal class BrowserToolSessionLease internal constructor(
    private val hostSession: BrowserToolSession,
    private val binding: BrowserSessionAccess.ProviderBinding?,
    internal val registrationPlan: BrowserSessionRegistrationPlan?,
    private val providerSession: BrowserProviderSession? = null,
) : BrowserToolSession, AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val providerFailed = AtomicBoolean(false)
    private val providerClosed = AtomicBoolean(false)
    @Volatile private var resourceLease: AutoCloseable? = null

    // The provider adapts a host-owned session; it cannot change the identity used by host routing.
    override val sessionKey: String get() = hostSession.sessionKey

    internal fun attachResourceLease(lease: AutoCloseable) {
        resourceLease = lease
        if (closed.get()) resourceLease?.let { runCatching { it.close() } }
    }

    override fun execute(
        context: Context,
        args: JSONObject,
        runId: String,
        toolCallId: String,
        checkCancellation: () -> Unit,
    ): BrowserToolResult = invoke(checkCancellation, args, devtools = false) { session, checkActive, invocationArgs ->
        session.execute(context, invocationArgs, runId, toolCallId, checkActive)
    }

    override fun executeDevtools(
        context: Context,
        args: JSONObject,
        runId: String,
        toolCallId: String,
        checkCancellation: () -> Unit,
    ): BrowserToolResult = invoke(checkCancellation, args, devtools = true) { session, checkActive, invocationArgs ->
        session.executeDevtools(context, invocationArgs, runId, toolCallId, checkActive)
    }

    override fun interruptAgentAction(runId: String?) {
        runCatching { providerSession?.interruptAgentAction(runId) }
        runCatching { hostSession.interruptAgentAction(runId) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        interruptAgentAction(registrationPlan?.runId)
        closeProviderSession()
        resourceLease?.let { runCatching { it.close() } }
        resourceLease = null
    }

    private fun invoke(
        callerCancellation: () -> Unit,
        args: JSONObject,
        devtools: Boolean,
        operation: (
            session: BrowserToolSession,
            checkCancellation: () -> Unit,
            args: JSONObject,
        ) -> BrowserToolResult,
    ): BrowserToolResult {
        val checkActive = {
            checkBrowserThreadCancellation()
            callerCancellation()
            if (closed.get() || (binding != null && !binding.isActive())) {
                close()
                throw AgentRunCancelledException()
            }
        }
        checkActive()
        val invocationArgs = JSONObject(args.toString())
        val useProvider = providerSession != null && binding != null && !providerFailed.get()
        if (!useProvider) return operation(hostSession, checkActive, invocationArgs).also { checkActive() }

        val activeBinding = requireNotNull(binding)
        val callerFailure = AtomicReference<Throwable?>()
        val checkProvider = {
            try {
                checkActive()
            } catch (failure: Throwable) {
                callerFailure.set(failure)
                throw failure
            }
        }
        val providerArgs = JSONObject(invocationArgs.toString())
        val result = try {
            PluginCrashGuard.run(activeBinding.ownerId) {
                operation(requireNotNull(providerSession), checkProvider, providerArgs)
            }
        } catch (failure: Throwable) {
            callerFailure.get()?.let { throw it }
            try {
                checkBrowserThreadCancellation(failure)
            } catch (cancelled: AgentRunCancelledException) {
                close()
                throw cancelled
            }
            if (failure is AgentRunCancelledException || failure is CancellationException) {
                close()
                throw failure
            }
            val firstProviderFailure = providerFailed.compareAndSet(false, true)
            closeProviderSession()
            if (firstProviderFailure) activeBinding.recordFailure(failure)
            checkActive()
            if (canRetryOnHost(invocationArgs, devtools)) {
                operation(hostSession, checkActive, invocationArgs).also { checkActive() }
            } else {
                failedProviderResult(failure)
            }
        }
        callerFailure.get()?.let { throw it }
        checkActive()
        return result
    }

    private fun canRetryOnHost(args: JSONObject, devtools: Boolean): Boolean {
        val action = args.optString("action").trim().lowercase(java.util.Locale.ROOT)
        return if (devtools) {
            action in setOf("console", "network", "network_body", "dom", "query", "download_status") &&
                !args.optBoolean("clear", false)
        } else {
            action in setOf(
                "get_readable", "get_text", "find_elements", "screenshot", "get_page_info", "wait_for_selector",
            )
        }
    }

    private fun failedProviderResult(failure: Throwable): BrowserToolResult = BrowserToolResult(
        JSONObject()
            .put("ok", false)
            .put("status", "error")
            .put("code", "BROWSER_PROVIDER_FAILED")
            .put("message", failure.message ?: "Browser provider failed; action was not replayed")
            .toString(),
    )

    private fun closeProviderSession() {
        if (providerClosed.compareAndSet(false, true)) runCatching { providerSession?.close() }
    }
}

private fun checkBrowserThreadCancellation(failure: Throwable? = null) {
    if (failure is InterruptedException) Thread.currentThread().interrupt()
    if (Thread.currentThread().isInterrupted) throw AgentRunCancelledException()
}
