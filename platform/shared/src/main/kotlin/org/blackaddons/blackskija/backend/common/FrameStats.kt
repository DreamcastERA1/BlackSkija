package org.blackaddons.blackskija.backend.common

import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

// Opt-in reuse counters (-Dblackskija.frameStats=true); the README explains each number.
internal object FrameStats {

    private val PERIOD = 5.seconds

    private val LOG = LoggerFactory.getLogger("blackskija")

    val enabled = System.getProperty("blackskija.frameStats").toBoolean()

    var drawn = 0
    var volatile = 0
    var reused = 0

    private var frames = 0
    private var cpu = Duration.ZERO
    private var since = TimeSource.Monotonic.markNow()

    fun endFrame(composite: Duration) {
        cpu += composite
        frames++
        if (since.elapsedNow() < PERIOD) return
        LOG.info(
            "BlackSkija frames: {} drawn ({} always redrawn: items, entities, MC textures, video or blur), {} reused, " +
                "{} without Skija work; composite CPU {} us/frame",
            drawn, volatile, reused, frames - drawn - reused, (cpu / frames).inWholeMicroseconds,
        )
        drawn = 0
        volatile = 0
        reused = 0
        frames = 0
        cpu = Duration.ZERO
        since = TimeSource.Monotonic.markNow()
    }
}
