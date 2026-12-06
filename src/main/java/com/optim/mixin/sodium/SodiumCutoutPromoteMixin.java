package com.optim.mixin.sodium;

import com.optim.config.ClientConfig;
import com.optim.stats.OffloadTelemetry;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.ChunkRenderTypeSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Active when Sodium 0.8.x is installed.
 * Promotes dense leaf blocks from cutoutMipped -> solid on the CPU so Sodium compiles them
 * into the opaque solid terrain pass without fragment-shader 'discard' stalls, restoring
 * Hardware Early-Z / Forward Pixel Kill on tile-based mobile GPUs (e.g. Mali-G615).
 */
@Mixin(ItemBlockRenderTypes.class)
public abstract class SodiumCutoutPromoteMixin {
    private static final ChunkRenderTypeSet SOLID_SET = ChunkRenderTypeSet.of(RenderType.solid());

    @Inject(method = "getRenderLayers", at = @At("RETURN"), cancellable = true, require = 0)
    private static void optim$promoteLeavesToSolidSet(BlockState state, CallbackInfoReturnable<ChunkRenderTypeSet> cir) {
        if (ClientConfig.ENABLE_CUTOUT_PROMOTION.get() && state.getBlock() instanceof LeavesBlock) {
            ChunkRenderTypeSet current = cir.getReturnValue();
            if (current != null && current.contains(RenderType.cutoutMipped())) {
                OffloadTelemetry.TOTAL_CUTOUT_PROMOTED.incrementAndGet();
                cir.setReturnValue(SOLID_SET);
            }
        }
    }

    @Inject(method = "getChunkRenderType", at = @At("RETURN"), cancellable = true, require = 0)
    private static void optim$promoteLeavesToSolid(BlockState state, CallbackInfoReturnable<RenderType> cir) {
        if (ClientConfig.ENABLE_CUTOUT_PROMOTION.get() && state.getBlock() instanceof LeavesBlock) {
            if (cir.getReturnValue() == RenderType.cutoutMipped()) {
                OffloadTelemetry.TOTAL_CUTOUT_PROMOTED.incrementAndGet();
                cir.setReturnValue(RenderType.solid());
            }
        }
    }
}
