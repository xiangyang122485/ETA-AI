package io.github.mangi.eta.agent.virtualdisplay

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.view.Surface
import androidx.annotation.RequiresApi

@RequiresApi(34)
internal object Api34VirtualDisplayFactory {
    fun create(
        manager: DisplayManager,
        name: String,
        width: Int,
        height: Int,
        densityDpi: Int,
        surface: Surface,
        flags: Int,
    ): VirtualDisplay? = manager.createVirtualDisplay(
        VirtualDisplayConfig.Builder(name, width, height, densityDpi)
            .setSurface(surface)
            .setFlags(flags)
            .build(),
    )
}
