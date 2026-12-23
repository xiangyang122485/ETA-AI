package io.github.mangi.eta.ui.screens.plugins

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import io.github.mangi.eta.plugin.EtapRegistryCandidate
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import top.yukonga.miuix.kmp.theme.MiuixTheme

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class EtapRegistryPickerUiTest {
    @Test
    fun searchAndCandidateRowsAppearInComposeSemantics() = withPicker(query = "") { texts ->
        assertTrue(texts.contains("Search plugins"))
        assertTrue(texts.any { it.contains("Demo Plugin 1.2.3") })
    }

    @Test
    fun unmatchedSearchShowsEmptyResultFeedback() = withPicker(query = "missing") { texts ->
        assertTrue(texts.contains("Search plugins"))
        assertTrue(texts.contains("No plugins match this search"))
    }

    private fun withPicker(query: String, verify: (List<String>) -> Unit) {
        val candidate = EtapRegistryCandidate(
            pluginId = "eta.demo",
            name = "Demo Plugin",
            version = "1.2.3",
            archiveDigest = "a".repeat(64),
            source = io.github.mangi.eta.plugin.EtapRegistrySource("remote", "https://registry.example/demo.etap", "publisher"),
            summary = "A sample tool",
        )
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(controller.get())
        try {
            controller.get().setContentView(view)
            view.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    MiuixTheme {
                        Column {
                            EtapRegistryPicker(
                                candidates = listOf(candidate),
                                title = {},
                                emptyContent = { top.yukonga.miuix.kmp.basic.Text("No candidates") },
                                onCandidateSelected = {},
                                searchQuery = query,
                                onSearchQueryChange = {},
                            )
                        }
                    }
                }
            }
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            view.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.AT_MOST))
            view.layout(0, 0, 320, view.measuredHeight)
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            val ownerView = view.getChildAt(0)
            val owner = ownerView.javaClass.getMethod("getSemanticsOwner").invoke(ownerView) as androidx.compose.ui.semantics.SemanticsOwner
            verify(descendants(owner.unmergedRootSemanticsNode).flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            })
        } finally {
            view.disposeComposition()
            controller.pause().stop().destroy()
        }
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> =
        listOf(node) + node.children.flatMap(::descendants)
}
