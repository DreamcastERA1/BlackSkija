package org.blackaddons.blackskija.compat

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.GuiPipeline
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier

internal val GUI_TEXTURED_PREMULTIPLIED_ALPHA: GuiPipeline get() = GuiPipeline.TEXTURED_PREMULTIPLIED_ALPHA

internal fun mcTextureView(id: Identifier): GpuTextureView =
    Minecraft.getInstance().textureManager.getTexture(id).textureView()

internal fun mcAtlas(id: Identifier): TextureAtlas? =
    runCatching { Minecraft.getInstance().atlasManager.getAtlasOrThrow(id) }.getOrNull()

internal fun atlasView(atlas: TextureAtlas): GpuTextureView = atlas.texture.textureView()

internal fun addHudLast(id: Identifier, draw: () -> Unit) {
    HudElementRegistry.addLast(id) { _ -> draw() }
}

/** Screen with the version's `extractBackground` spelling folded into [extractBackdrop]. */
abstract class CompatScreen(title: Component) : Screen(title) {
    final override fun extractBackground(graphics: GuiGraphicsExtractor) = extractBackdrop(graphics)

    protected abstract fun extractBackdrop(graphics: GuiGraphicsExtractor)

    protected fun extractVanillaBackground(graphics: GuiGraphicsExtractor) = super.extractBackground(graphics)
}
