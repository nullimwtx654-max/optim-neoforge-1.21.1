package com.optim.mixin;

import com.optim.cull.RenderSectionDuck;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(SectionRenderDispatcher.RenderSection.class)
public abstract class RenderSectionMixin implements RenderSectionDuck {
    @Unique
    private boolean optim$cpuCulled = false;

    @Override
    public boolean optim$isCpuCulled() {
        return this.optim$cpuCulled;
    }

    @Override
    public void optim$setCpuCulled(boolean culled) {
        this.optim$cpuCulled = culled;
    }
}
