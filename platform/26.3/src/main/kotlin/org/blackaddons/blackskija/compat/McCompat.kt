package org.blackaddons.blackskija.compat

import com.mojang.renderpearl.api.pipeline.RenderPipeline
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier

internal val GUI_TEXTURED_PREMULTIPLIED_ALPHA: RenderPipeline get() = RenderPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA

internal fun mcTextureView(id: Identifier): GpuTextureView =
    Minecraft.getInstance().textureManager.getTexture(id).textureView

internal fun mcAtlas(id: Identifier): TextureAtlas? = Minecraft.getInstance().textureManager.getTexture(id) as? TextureAtlas

internal fun atlasView(atlas: TextureAtlas): GpuTextureView = atlas.textureView

internal fun addHudLast(id: Identifier, draw: () -> Unit) {
    HudElementRegistry.addLast(id) { _, _ -> draw() }
}

/** Screen with the version's `extractBackground` spelling folded into [extractBackdrop]. */
abstract class CompatScreen(title: Component) : Screen(title) {
    private var mouseX = 0
    private var mouseY = 0
    private var partialTick = 0f

    final override fun extractBackground(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partialTick: Float) {
        this.mouseX = mouseX
        this.mouseY = mouseY
        this.partialTick = partialTick
        extractBackdrop(graphics)
    }

    protected abstract fun extractBackdrop(graphics: GuiGraphicsExtractor)

    protected fun extractVanillaBackground(graphics: GuiGraphicsExtractor) =
        super.extractBackground(graphics, mouseX, mouseY, partialTick)
}
