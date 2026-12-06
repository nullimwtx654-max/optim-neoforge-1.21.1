package com.optim.mixin;

import com.optim.mesh.GreedySectionMesher;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexSorting;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.chunk.RenderChunkRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.event.AddSectionGeometryEvent;
import net.neoforged.neoforge.client.model.data.ModelData;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Hooks NeoForge 1.21.1 SectionCompiler.compile(...) on background chunk worker threads:
 *  1. HEAD: Pre-scans the 16x16x16 section, caches lightmap, classifies greedy-eligible & cutout-promoted
 *     blocks, and extracts the Largest Inscribed Solid Occluder Box for CPU Hi-Z culling.
 *  2. renderBatched redirect: Skips vanilla per-block quad emission for blocks handled by the greedy mesher
 *     (while complex blocks like stairs, slabs, flowers, redstone, and modded models render normally).
 *  3. map.entrySet() redirect: Injects all 2D greedy-merged super-quads into the section's solid BufferBuilder
 *     right before vanilla finalizes MeshData layers — zero LocalCapture brittleness!
 */
@Mixin(SectionCompiler.class)
public abstract class SectionCompilerMixin {
    @Shadow
    @Final
    private BlockRenderDispatcher blockRenderer;

    @Shadow
    protected abstract BufferBuilder getOrBeginLayer(
            Map<RenderType, BufferBuilder> bufferLayers,
            SectionBufferBuilderPack sectionBufferBuilderPack,
            RenderType renderType
    );

    @Unique
    private static final ThreadLocal<CompileContext> optim$CTX = new ThreadLocal<>();

    @Unique
    private static final class CompileContext {
        SectionPos sectionPos;
        RenderChunkRegion region;
        SectionBufferBuilderPack bufferPack;
        boolean[] greedyHandled;
        boolean hasGreedyBlocks;
    }

    @Inject(
            method = "compile(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderChunkRegion;Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;Ljava/util/List;)Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;",
            at = @At("HEAD")
    )
    private void optim$onCompileHead(
            SectionPos sectionPos,
            RenderChunkRegion region,
            VertexSorting vertexSorting,
            SectionBufferBuilderPack sectionBufferBuilderPack,
            List<AddSectionGeometryEvent.AdditionalSectionRenderer> additionalRenderers,
            CallbackInfoReturnable<SectionCompiler.Results> cir
    ) {
        CompileContext ctx = new CompileContext();
        ctx.sectionPos = sectionPos;
        ctx.region = region;
        ctx.bufferPack = sectionBufferBuilderPack;
        ctx.hasGreedyBlocks = GreedySectionMesher.prepareSection(sectionPos, region, this.blockRenderer);
        ctx.greedyHandled = GreedySectionMesher.getCurrentHandledMask();
        optim$CTX.set(ctx);
    }

    @Redirect(
            method = "compile(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderChunkRegion;Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;Ljava/util/List;)Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/block/BlockRenderDispatcher;renderBatched(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/BlockAndTintGetter;Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;ZLnet/minecraft/util/RandomSource;Lnet/neoforged/neoforge/client/model/data/ModelData;Lnet/minecraft/client/renderer/RenderType;)V"
            )
    )
    private void optim$skipGreedyHandledBlock(
            BlockRenderDispatcher dispatcher,
            BlockState state,
            BlockPos pos,
            BlockAndTintGetter level,
            PoseStack poseStack,
            VertexConsumer consumer,
            boolean checkSides,
            RandomSource random,
            ModelData modelData,
            RenderType renderType
    ) {
        CompileContext ctx = optim$CTX.get();
        if (ctx != null && ctx.hasGreedyBlocks) {
            int lx = pos.getX() & 15;
            int ly = pos.getY() & 15;
            int lz = pos.getZ() & 15;
            int idx = (ly << 8) | (lz << 4) | lx;
            if (ctx.greedyHandled[idx]) {
                return; // Emitted as merged super-quads by GreedySectionMesher!
            }
        }
        dispatcher.renderBatched(state, pos, level, poseStack, consumer, checkSides, random, modelData, renderType);
    }

    @Redirect(
            method = "compile(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderChunkRegion;Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;Ljava/util/List;)Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/Map;entrySet()Ljava/util/Set;"
            )
    )
    private Set<Map.Entry<RenderType, BufferBuilder>> optim$emitGreedyQuadsBeforeFinalize(
            Map<RenderType, BufferBuilder> bufferLayers
    ) {
        CompileContext ctx = optim$CTX.get();
        if (ctx != null && ctx.hasGreedyBlocks) {
            GreedySectionMesher.emitPreparedGreedyMesh(
                    ctx.sectionPos,
                    ctx.region,
                    this.blockRenderer,
                    rt -> this.getOrBeginLayer(bufferLayers, ctx.bufferPack, rt)
            );
        }
        return bufferLayers.entrySet();
    }

    @Inject(
            method = "compile(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderChunkRegion;Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;Ljava/util/List;)Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;",
            at = @At("RETURN")
    )
    private void optim$onCompileReturn(
            SectionPos sectionPos,
            RenderChunkRegion region,
            VertexSorting vertexSorting,
            SectionBufferBuilderPack sectionBufferBuilderPack,
            List<AddSectionGeometryEvent.AdditionalSectionRenderer> additionalRenderers,
            CallbackInfoReturnable<SectionCompiler.Results> cir
    ) {
        optim$CTX.remove();
    }
}
