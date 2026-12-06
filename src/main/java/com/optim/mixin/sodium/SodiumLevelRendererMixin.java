package com.optim.mixin.sodium;

import com.optim.cull.SectionMetadataRegistry;
import com.optim.sodium.SodiumBridge;
import com.optim.sodium.SodiumSectionMetadataScanner;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Active only when Sodium 0.8.x is installed.
 * Hooks LevelRenderer.prepareCullFrustum (which Sodium does NOT overwrite) to rebuild
 * Optim's CPU Software Hi-Z Depth Pyramid right before Sodium runs its OcclusionCuller,
 * and invalidates cached section occluders whenever blocks change.
 */
@Mixin(LevelRenderer.class)
public abstract class SodiumLevelRendererMixin {
    @Inject(method = "prepareCullFrustum", at = @At("TAIL"))
    private void optim$sodiumBuildCpuHiZ(
            Vec3 cameraPosition,
            Matrix4f frustumMatrix,
            Matrix4f projectionMatrix,
            CallbackInfo ci
    ) {
        SodiumSectionMetadataScanner.beginFrame();
        Minecraft mc = Minecraft.getInstance();
        int screenW = mc.getWindow().getWidth();
        int screenH = mc.getWindow().getHeight();
        SodiumBridge.SHARED_HIZ_CULLER.buildPyramidForSodium(
                cameraPosition.x,
                cameraPosition.y,
                cameraPosition.z,
                frustumMatrix,
                projectionMatrix,
                screenW,
                screenH
        );
    }

    @Inject(method = "setSectionDirty(IIIZ)V", at = @At("HEAD"), require = 0)
    private void optim$invalidateDirtySection(int x, int y, int z, boolean reRenderOnMainThread, CallbackInfo ci) {
        SectionMetadataRegistry.remove(SectionPos.asLong(x, y, z));
    }
}
