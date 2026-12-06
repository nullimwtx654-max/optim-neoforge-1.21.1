package com.optim;

import com.optim.atlas.SpriteAnalysisCache;
import com.optim.client.DebugOverlayHandler;
import com.optim.client.OffloadCommands;
import com.optim.config.ClientConfig;
import com.optim.cull.SectionMetadataRegistry;
import com.mojang.logging.LogUtils;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.TextureAtlasStitchedEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.slf4j.Logger;

@Mod(value = OptimMod.MOD_ID, dist = Dist.CLIENT)
public final class OptimMod {
    public static final String MOD_ID = "optim";
    public static final Logger LOGGER = LogUtils.getLogger();

    public OptimMod(IEventBus modEventBus, ModContainer modContainer) {
        modContainer.registerConfig(ModConfig.Type.CLIENT, ClientConfig.SPEC);

        // Invalidate CPU sprite variance & alpha cache whenever the block atlas reloads
        modEventBus.addListener(this::onTextureAtlasStitched);

        // Register NeoForge game-bus client listeners (F3 telemetry, /optim command, world unload cleanup)
        NeoForge.EVENT_BUS.addListener(DebugOverlayHandler::onDebugText);
        NeoForge.EVENT_BUS.addListener(OffloadCommands::onRegisterClientCommands);
        NeoForge.EVENT_BUS.addListener(this::onLoggingOut);

        LOGGER.info("[Optim] Initialized GPU->CPU offload pipeline (Greedy Meshing + CPU Hi-Z + Early-Z Sort + Cutout Promotion + Face-Cone Culling)");
    }

    private void onTextureAtlasStitched(TextureAtlasStitchedEvent event) {
        SpriteAnalysisCache.clear();
        LOGGER.debug("[Optim] Cleared sprite analysis cache after atlas stitch: {}", event.getAtlas().location());
    }

    private void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        SectionMetadataRegistry.clear();
    }
}
