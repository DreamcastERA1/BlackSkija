package org.blackaddons.blackskija.backend.common

import com.mojang.blaze3d.systems.RenderSystem
import org.slf4j.LoggerFactory

internal object SkijaBackends {

    private val LOG = LoggerFactory.getLogger("blackskija")

    val activeName: String get() = active?.displayName ?: "—"

    private var cached: SkijaBackend? = null
    private var warnedUnsupported = false

    val active: SkijaBackend?
        get() {
            cached?.let { return it }
            val device = RenderSystem.getDevice()
            val resolved = SkijaBackendResolver.resolve(device)
            if (resolved != null) {
                cached = resolved
            } else if (!warnedUnsupported) {
                warnedUnsupported = true
                LOG.warn("No Skija backend for GPU device {}; BlackSkija overlay and HUD disabled", device.javaClass.name)
            }
            return resolved
        }
}
