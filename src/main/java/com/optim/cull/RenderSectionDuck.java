package com.optim.cull;

/**
 * Duck interface mixed into net.minecraft.client.renderer.chunk.SectionRenderDispatcher$RenderSection
 * so the CPU Hi-Z / Face-Cone / Sub-Pixel culling pass can mark culled sections with O(1) field access
 * and zero HashMap lookups during LevelRenderer.renderSectionLayer.
 */
public interface RenderSectionDuck {
    boolean optim$isCpuCulled();
    void optim$setCpuCulled(boolean culled);
}
