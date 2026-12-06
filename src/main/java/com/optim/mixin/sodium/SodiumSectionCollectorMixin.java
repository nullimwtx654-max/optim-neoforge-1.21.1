package com.optim.mixin.sodium;

import com.optim.cull.SectionMetadata;
import com.optim.sodium.SodiumBridge;
import com.optim.sodium.SodiumSectionMetadataScanner;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks Sodium 0.8.x's SectionCollector.visit(RenderSection) right as Sodium collects visible
 * sections for GPU multi-draw submission.
 *
 * Tests each candidate RenderSection against Optim's CPU Software Hi-Z Depth Pyramid and
 * Sub-Pixel Footprint Culler; if hidden behind solid terrain, cancels visit() so Sodium
 * skips submitting that section to the GPU completely!
 */
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.chunk.lists.SectionCollector", remap = false)
public abstract class SodiumSectionCollectorMixin {
    @Unique
    private final int[] optim$coords = new int[3];

    @Inject(method = "visit", at = @At("HEAD"), cancellable = true, require = 0)
    private void optim$cpuHiZCullSodiumSection(@Coerce Object renderSection, CallbackInfo ci) {
        if (!SodiumBridge.resolveSectionCoords(renderSection, this.optim$coords)) {
            return;
        }

        int cx = this.optim$coords[0];
        int cy = this.optim$coords[1];
        int cz = this.optim$coords[2];

        SectionMetadata meta = SodiumSectionMetadataScanner.getOrScan(cx, cy, cz);
        if (meta == null || !meta.hasGeometry) {
            return;
        }

        if (SodiumBridge.SHARED_HIZ_CULLER.shouldCullSodiumSection(cx, cy, cz, meta)) {
            ci.cancel();
        }
    }
}
