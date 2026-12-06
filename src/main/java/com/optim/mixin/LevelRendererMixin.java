package com.optim.mixin;

import com.optim.config.ClientConfig;
import com.optim.cull.CpuFrontToBackSorter;
import com.optim.cull.CpuHiZOcclusionCuller;
import com.optim.cull.RenderSectionDuck;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks LevelRenderer on the client render thread to execute:
 *  1. CPU O(N) 64-Bucket Front-to-Back Sorting (maximizes GPU Hardware Early-Z / Forward Pixel Kill)
 *  2. CPU Software Hi-Z Occlusion Culling + Directional Face-Cone + Sub-Pixel Culling
 *  3. Zero-overhead GPU draw-call skipping by returning CompiledSection.UNCOMPILED for CPU-culled sections.
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {
    @Shadow
    @Final
    private ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections;

    @Unique
    private final CpuFrontToBackSorter optim$sorter = new CpuFrontToBackSorter();

    @Unique
    private final CpuHiZOcclusionCuller optim$hizCuller = new CpuHiZOcclusionCuller();

    @Inject(
            method = "prepareCullFrustum",
            at = @At("TAIL")
    )
    private void optim$afterPrepareCullFrustum(
            Vec3 cameraPosition,
            Matrix4f frustumMatrix,
            Matrix4f projectionMatrix,
            CallbackInfo ci
    ) {
        if (this.visibleSections == null || this.visibleSections.isEmpty()) {
            return;
        }

        // Step 1: Sort visibleSections front-to-back on CPU in O(N)
        if (ClientConfig.ENABLE_FRONT_TO_BACK_SORT.get()) {
            this.optim$sorter.sortFrontToBack(
                    this.visibleSections,
                    cameraPosition.x,
                    cameraPosition.y,
                    cameraPosition.z
            );
        }

        // Step 2: Run CPU Software Hi-Z Occlusion + Face-Cone + Sub-Pixel Culling
        Minecraft mc = Minecraft.getInstance();
        int screenW = mc.getWindow().getWidth();
        int screenH = mc.getWindow().getHeight();
        this.optim$hizCuller.runFrameCullingPass(
                this.visibleSections,
                cameraPosition.x,
                cameraPosition.y,
                cameraPosition.z,
                frustumMatrix,
                projectionMatrix,
                screenW,
                screenH
        );
    }

    /**
     * Redirects RenderSection.getCompiled() inside renderSectionLayer().
     * If our CPU culling pass marked this section as occluded, back-facing, or sub-pixel,
     * returning CompiledSection.UNCOMPILED makes vanilla skip getBuffer(), bind(), and drawWithShader()
     * with zero NPE risk and zero GPU state changes.
     */
    @Redirect(
            method = "renderSectionLayer",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection;getCompiled()Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$CompiledSection;"
            )
    )
    private SectionRenderDispatcher.CompiledSection optim$skipCpuCulledSection(
            SectionRenderDispatcher.RenderSection section
    ) {
        if (((RenderSectionDuck) section).optim$isCpuCulled()) {
            return SectionRenderDispatcher.CompiledSection.UNCOMPILED;
        }
        return section.getCompiled();
    }
}
