package org.blackaddons.blackskija.backend.common

import com.mojang.blaze3d.systems.RenderSystem
import org.blackaddons.blackskija.compat.FilterMode
import org.blackaddons.blackskija.compat.GUI_TEXTURED_PREMULTIPLIED_ALPHA
import org.blackaddons.blackskija.compat.GpuTexture
import org.blackaddons.blackskija.compat.GpuTextureView
import io.github.humbleui.skija.Surface
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.render.TextureSetup
import net.minecraft.client.renderer.state.gui.BlitRenderState
import net.minecraft.client.renderer.state.gui.GuiRenderState
import org.blackaddons.blackskija.api.DeferredFree
import org.blackaddons.blackskija.api.FrameSignature
import org.blackaddons.blackskija.api.Skija
import org.blackaddons.blackskija.api.SkijaFonts
import org.blackaddons.blackskija.api.SkijaProfiler
import org.blackaddons.blackskija.api.TextLayoutCache
import org.blackaddons.blackskija.api.draw.SkijaEntity
import org.blackaddons.blackskija.api.draw.SkijaItems
import org.blackaddons.blackskija.api.screen.SkijaOverlay
import org.blackaddons.blackskija.backend.common.SkijaCompositor.composite
import org.blackaddons.blackskija.backend.natives.SkijaNatives
import org.blackaddons.blackskija.mixin.GuiGraphicsExtractorAccessor
import org.joml.Matrix3x2f
import org.slf4j.LoggerFactory
import kotlin.time.measureTime

object SkijaCompositor {

    private val LOG = LoggerFactory.getLogger("blackskija")

    private const val UI_TEXTURE_USAGE = 0xf

    // Framebuffer pixels per gui unit, as vanilla's gui projection (width / guiScale) has it.
    internal val guiScale: Float
        get() = Minecraft.getInstance().window.guiScale.coerceAtLeast(1).toFloat()

    /**
     * One UI buffer: we draw into it and blit it in the same frame (0 latency). Ordering between our
     * write and MC's blit comes from SkijaBackend.release, so no double buffer is needed.
     */
    private class Target(val name: String) {
        var texture: GpuTexture? = null
        var view: GpuTextureView? = null
        var surface: Surface? = null
        var width = 0
        var height = 0

        fun matches(w: Int, h: Int) = surface != null && width == w && height == h

        /** (Re)creates the texture, view and Surface only when missing or the window resized. */
        fun ensure(backend: SkijaBackend, w: Int, h: Int) {
            if (matches(w, h)) return
            close()
            val tex = UiTexture.create(name, UI_TEXTURE_USAGE, w, h)
            val v = RenderSystem.getDevice().createTextureView(tex)
            val surf = backend.wrapTarget(v)
            texture = tex
            view = v
            surface = surf
            width = w
            height = h
        }

        fun close() {
            surface?.let { SkijaBackends.active?.releaseTarget(it) }
            surface?.close()
            view?.close()
            texture?.close()
            surface = null
            view = null
            texture = null
            width = 0
            height = 0
        }
    }

    // Two buffers, because the frame is blitted at two different depths. Anything a HUD hook queued
    // belongs *under* screens and overlays; anything queued afterwards (a Skija screen, tooltips)
    // belongs on top. One buffer cannot be sampled at two depths without also showing the other's
    // content, so each blit gets its own.
    // A third, opt-in buffer sits between them when a consumer calls [markScreenLayer]; it is only
    // allocated once something asks for it.
    private val hudTarget = Target("blackskija hud")
    private val drawn = ArrayList<GpuTextureView>(3)
    private val screenTarget = Target("blackskija screen")
    private val overlayTarget = Target("blackskija ui")

    // Ops queued when the HUD finished extracting — the split between the two buffers. -1 when the
    // boundary wasn't reached this frame (no HUD, or no buffer yet), which sends everything on top.
    private var hudSplit = -1

    // Same for [markScreenLayer]: ops queued up to here, after the HUD's, go to the screen buffer.
    private var screenSplit = -1
    private var screenWanted = false

    private var warmed = false

    /*
     * True while Minecraft extracts the GUI. A `GuiRenderer.render` in that window is another mod
     * flushing a partial frame into its own target (Gnetum caches the HUD that way); the queue belongs
     * to the frame's real render, and a second composite would redraw buffers the first one's blits
     * still read on Vulkan. Set from GuiExtractMixin (Java), so public despite being internal use.
     */
    @JvmField
    var extracting = false

    /**
     * Records where the HUD's draws end and reserves their place in the GUI's depth order, by
     * registering the blit into the layer that is current *right now* — while `Gui` has extracted
     * the HUD but not yet the overlay or the screen, both of which open a new stratum. The blit only
     * references the texture; it is filled later, in [composite]. Registering it there instead would
     * put it in the topmost layer, painting the HUD over the pause menu and the resource-pack overlay.
     *
     * Called from GuiExtractMixin (Java); must stay public despite being internal use.
     */
    fun markHudLayer(guiRenderState: GuiRenderState) {
        if (!SkijaNatives.ready) return
        val backend = SkijaBackends.active ?: return

        // Nothing queued by a HUD hook -> nothing to place under the screens.
        val queued = Skija.size()
        if (queued == 0) return

        val window = Minecraft.getInstance().window
        // The buffer is created in composite(), so on the first frame (and the frame a resize lands)
        // there is none to point at yet. Leave the split unset: this frame's HUD composites on top,
        // as it used to, and the next frame has its buffer.
        if (!hudTarget.matches(window.width, window.height)) return
        val blitView = hudTarget.view ?: return

        hudSplit = queued
        addBlit(guiRenderState, backend, blitView, window.guiScaledWidth, window.guiScaledHeight)
    }

    /**
     * Composites everything queued since the HUD into a stratum of its own, opened right now, instead
     * of on top of the whole frame. Call it from a screen's extraction when its Skija draws should stay
     * under what the screen extracts afterwards, e.g. right before `extractDeferredElements` to stay
     * under the screen's tooltip. Draws queued after this call still go on top.
     *
     * At most once per frame. The buffer is created on the first call, so that frame composites on top.
     */
    fun markScreenLayer(graphics: GuiGraphicsExtractor) {
        if (!SkijaNatives.ready) return
        val backend = SkijaBackends.active ?: return
        val queued = Skija.size()
        if (queued <= hudSplit.coerceAtLeast(0)) return

        screenWanted = true
        val window = Minecraft.getInstance().window
        if (!screenTarget.matches(window.width, window.height)) return
        val blitView = screenTarget.view ?: return

        screenSplit = queued
        val guiRenderState = (graphics as GuiGraphicsExtractorAccessor).`blackskija$guiRenderState`()
        guiRenderState.nextStratum()
        addBlit(guiRenderState, backend, blitView, window.guiScaledWidth, window.guiScaledHeight)
    }

    // Called from GuiRendererMixin (Java); must stay public despite being internal use.
    fun composite(guiRenderState: GuiRenderState) {
        if (!FrameStats.enabled) return compositeFrame(guiRenderState)
        FrameStats.endFrame(measureTime { compositeFrame(guiRenderState) })
    }

    private fun compositeFrame(guiRenderState: GuiRenderState) {
        if (!SkijaNatives.ready) {
            // Drop anything HUD hooks queued before the native finished provisioning.
            Skija.discard()
            return
        }
        // No supported backend (a GPU API we don't adapt): disable, don't crash.
        val backend = SkijaBackends.active ?: run {
            SkijaOverlay.enabled = false
            Skija.discard()
            return
        }
        SkijaProfiler.drainGpu(backend)

        // One-time: realise the Skija GPU context on the first ready frame, so the user's first
        // overlay open doesn't eat the makeVulkan/makeGL cost as a hitch.
        if (!warmed) {
            warmed = true
            warmContext(backend)
        }

        // Fast path: overlay off and nothing queued -> no GL work. Once there IS content we must NOT
        // skip: content()/HUD borrow MC textures (real GL) that has to run inside saveState..restoreState;
        // running it before saveState poisons the snapshot and MC then renders the item atlas on the
        // wrong state (the GL dark-item bug).
        if (!SkijaOverlay.enabled && !Skija.hasContent()) {
            return
        }

        // Before saveState, so an unchanged GL frame skips the snapshot; the overlay's content() must run inside it.
        if (!SkijaOverlay.enabled && reuseLastFrame(guiRenderState, backend)) {
            endBatch()
            return
        }

        backend.saveState()
        try {
            // resetGLAll first so Skija re-reads MC's GL before any borrow during content().
            backend.onBeginFrame()

            // Item draws register into MC's render state, so this brackets the draw phase: the
            // optional content callback plus any HUD calls already queued for this frame.
            SkijaItems.beginFrame(guiRenderState)
            SkijaEntity.beginFrame(guiRenderState)
            if (SkijaOverlay.enabled) {
                try {
                    SkijaOverlay.content()
                } catch (e: Throwable) {
                    LOG.error("Skija content draw failed", e)
                }
            }

            // Nothing queued this frame -> skip GPU work. The buffer keeps last frame's contents;
            // with nothing to blit we just don't blit, and a resuming HUD composites fresh next frame.
            if (!Skija.hasContent()) {
                return
            }

            val mc = Minecraft.getInstance()
            val window = mc.window
            val w = window.width
            val h = window.height
            if (window.isIconified || w <= 0 || h <= 0) return
            if (SkijaOverlay.enabled && reuseLastFrame(guiRenderState, backend)) return

            hudTarget.ensure(backend, w, h)
            if (screenWanted) screenTarget.ensure(backend, w, h)

            /*
             * captures the background before any skija rendering is done
             * this was the only way I could figure out how to get it to work on Vulkan, Vulkan's framebuffer wasn't being cleared the same way as OpenGL
             * so it was causing our HUD elements to be included in the blur source
             */
            if (Skija.blurRequested) BlurSource.capture(backend)

            val pose = Matrix3x2f().scale(guiScale)

            // markHudLayer already registered this buffer's blit, down at the HUD's depth; all that
            // is left is to fill it with the ops queued up to the split.
            drawn.clear()
            if (hudSplit > 0) render(backend, hudTarget, pose, 0, hudSplit)
            val screenFrom = hudSplit.coerceAtLeast(0)
            if (screenSplit > screenFrom) render(backend, screenTarget, pose, screenFrom, screenSplit)

            // Everything queued after the HUD finished — a Skija screen, tooltips — plus whatever
            // content() just added. It goes on top, in a stratum of its own; see [addTopmostBlit].
            val overlayFrom = maxOf(hudSplit, screenSplit, 0)
            if (Skija.size() > overlayFrom) {
                overlayTarget.ensure(backend, w, h)
                render(backend, overlayTarget, pose, overlayFrom, Int.MAX_VALUE)
                overlayTarget.view?.let { addTopmostBlit(guiRenderState, backend, it, window.guiScaledWidth, window.guiScaledHeight) }
            }
            /* One submit for every buffer drawn, and release() below hands them back with one barrier: each is a queue submission. */
            if (drawn.isNotEmpty()) {
                backend.acquire(drawn, WrappedTextureCache.borrowed)
                backend.submit()
                FrameSignature.commit()
                FrameStats.drawn++
            }
        } catch (t: Throwable) {
            LOG.error("BlackSkija compositing failed - disabling overlay", t)
            SkijaOverlay.enabled = false
            FrameSignature.invalidate()
        } finally {
            backend.release()
            WrappedTextureCache.borrowed.clear()
            endBatch()
            Skija.blurRequested = false
            backend.restoreState()
            SkijaItems.endFrame()
            SkijaEntity.endFrame()
        }
    }

    private fun endBatch() {
        // One batch feeds both buffers, so it is cleared once, after the last range is replayed.
        Skija.discard()
        // Both ranges have been flushed and submitted by now, so nothing pending can still point
        // at a paragraph the replay evicted, or at a vector a caller deleted mid-frame. This is
        // the only safe moment to free either.
        TextLayoutCache.releaseEvicted()
        DeferredFree.release()
        hudSplit = -1
        screenSplit = -1
    }

    /*
     * No barrier is needed on Vulkan: release() left the buffers in GENERAL. The HUD and screen blits were
     * registered during extraction, so only the overlay's is added. Call at most once a frame: it signs.
     */
    private fun reuseLastFrame(guiRenderState: GuiRenderState, backend: SkijaBackend): Boolean {
        val window = Minecraft.getInstance().window
        val frameWide = arrayOf<Any?>(
            window.width, window.height, window.guiScaledWidth, window.guiScaledHeight,
            hudSplit, screenSplit, screenWanted, SkijaFonts.generation, Skija.antiAlias,
        )
        FrameSignature.sign(this, frameWide)
        if (!FrameSignature.matchesLast()) {
            if (FrameSignature.volatile) FrameStats.volatile++
            return false
        }
        if (Skija.size() > maxOf(hudSplit, screenSplit, 0)) {
            val view = overlayTarget.view ?: return false
            addTopmostBlit(guiRenderState, backend, view, window.guiScaledWidth, window.guiScaledHeight)
        }
        FrameStats.reused++
        return true
    }

    /** Replays `batch[from, to)` onto [target]'s surface and flushes it; the frame submits once at the end. */
    private fun render(backend: SkijaBackend, target: Target, pose: Matrix3x2f, from: Int, to: Int) {
        val surface = target.surface ?: return
        val view = target.view ?: return
        val canvas = surface.canvas
        // Re-read GL state immediately before the flush, not just once at frame start. Between the two
        // there is real Minecraft GL work — content() and the HUD borrow MC textures (item icons, entity
        // captures) — so by now Skia's cached idea of the bindings is stale, and it will happily skip a
        // bind it believes is already in effect. That shows up only on draws that *sample* a texture:
        // glyphs and borrowed MC textures corrupt while flat rects and gradients stay clean.
        backend.onBeginFrame()
        canvas.clear(0)
        val session = Skija.beginFlush(canvas, pose)
        try {
            var cursor = from
            for (range in SkijaProfiler.ranges(from, minOf(to, Skija.size()))) {
                if (cursor < range.start) Skija.flush(session, cursor, range.start)
                SkijaProfiler.measure(backend, range.name) {
                    Skija.flush(session, range.start, range.end)
                    backend.acquire(listOf(view), WrappedTextureCache.borrowed)
                    backend.context.flushAndSubmit(surface, false)
                }
                cursor = range.end
            }
            if (cursor < to) Skija.flush(session, cursor, to)
            backend.context.flush(surface)
        } finally {
            Skija.endFlush(session)
        }
        drawn += view
    }

    /**
     * Adds the overlay blit in a stratum of its own, so nothing Minecraft extracted this frame can
     * paint over it.
     *
     * "Current layer" is not the top of the frame. A layer holds its blits and its *glyphs*
     * separately and always draws the glyphs last (`GuiRenderState.forEachElement` walks
     * `elementStates` then `glyphStates` per node), and which layer is current at this point is
     * simply wherever the last thing Minecraft extracted happened to land. So an overlay blit added
     * here comes out underneath the text of that same layer — which is how a picture previewed over
     * the chat ended up beneath the chat lines, since a focused chat is extracted by `ChatScreen`
     * rather than by the HUD.
     *
     * A new stratum is appended after every existing one and traversed last, elements and glyphs
     * alike, which is the only placement that means "above everything" rather than "above some of
     * it". Safe here because extraction is over by the time `GuiRenderer.render` begins: the
     * strata are about to be walked, not added to.
     */
    private fun addTopmostBlit(
        guiRenderState: GuiRenderState, backend: SkijaBackend, blitView: GpuTextureView,
        guiScaledWidth: Int, guiScaledHeight: Int,
    ) {
        guiRenderState.nextStratum()
        addBlit(guiRenderState, backend, blitView, guiScaledWidth, guiScaledHeight)
    }

    /** Adds a full-screen blit of [blitView] into the GUI render state's current layer. */
    private fun addBlit(
        guiRenderState: GuiRenderState, backend: SkijaBackend, blitView: GpuTextureView,
        guiScaledWidth: Int, guiScaledHeight: Int,
    ) {
        val sampler = RenderSystem.getSamplerCache().getRepeat(FilterMode.NEAREST)
        // guiScaled* round up, so the quad overhangs the framebuffer; reach past 1 instead of stretching a texel row.
        val window = Minecraft.getInstance().window
        val uSpan = guiScaledWidth * guiScale / window.width.coerceAtLeast(1)
        val vSpan = guiScaledHeight * guiScale / window.height.coerceAtLeast(1)
        // BlitRenderState float order is u0, u1, v0, v1. Flip per backend (GL FBO is bottom-left).
        val u0 = if (backend.flipBlitU) 1f else 0f
        val u1 = if (backend.flipBlitU) 1f - uSpan else uSpan
        val v0 = if (backend.flipBlitV) 1f else 0f
        val v1 = if (backend.flipBlitV) 1f - vSpan else vSpan
        guiRenderState.addBlitToCurrentLayer(
            BlitRenderState(
                GUI_TEXTURED_PREMULTIPLIED_ALPHA,
                TextureSetup.singleTexture(blitView, sampler),
                Matrix3x2f(),
                0, 0, guiScaledWidth, guiScaledHeight,
                u0, u1, v0, v1,
                -1,
                null,
            ),
        )
    }

    // Forces the lazy DirectContext to be created now, off the first overlay-open frame, since
    // makeVulkan/makeGL is the bulk of that first-open freeze. Bracketed in saveState/restoreState so
    // GL context creation can't leave MC's state cache poisoned. On failure it's created lazily later.
    private fun warmContext(backend: SkijaBackend) {
        backend.saveState()
        try {
            val context = backend.context
            LOG.info("BlackSkija GPU context pre-warmed: {}", context)
        } catch (t: Throwable) {
            LOG.warn("BlackSkija context warmup failed (will create lazily on first use)", t)
        } finally {
            backend.restoreState()
        }
    }

    // Releases all GPU resources (buffers first, then the Skija context). Called from Minecraft.close.
    fun shutdown() {
        try {
            WrappedTextureCache.clear() // close borrowed images before the context that owns them
            hudTarget.close()
            screenTarget.close()
            overlayTarget.close()
            BlurSource.close()
            SkijaBackends.active?.dispose()
        } catch (e: Throwable) {
            LOG.warn("Skija shutdown cleanup failed", e)
        }
    }
}
