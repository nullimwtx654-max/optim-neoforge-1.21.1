package com.optim.client;

import com.optim.config.ClientConfig;
import com.optim.mixin.OptimMixinPlugin;
import com.optim.stats.OffloadTelemetry;
import net.neoforged.neoforge.client.event.CustomizeGuiOverlayEvent;

import java.util.List;
import java.util.Locale;

/**
 * Displays live GPU-to-CPU offload metrics on the F3 debug screen.
 */
public final class DebugOverlayHandler {
    private DebugOverlayHandler() {}

    public static void onDebugText(CustomizeGuiOverlayEvent.DebugText event) {
        if (!ClientConfig.SHOW_F3_TELEMETRY.get()) {
            return;
        }

        List<String> left = event.getLeft();
        left.add("");
        if (OptimMixinPlugin.isSodiumLoaded()) {
            left.add(String.format(
                    Locale.ROOT,
                    "[Optim | Sodium Mode] Cutout->Solid: %d | Hi-Z Occ=%d (CPU %.2fms)",
                    OffloadTelemetry.TOTAL_CUTOUT_PROMOTED.get(),
                    OffloadTelemetry.lastFrameOccludersRasterized,
                    OffloadTelemetry.lastFrameHiZMicros / 1000.0
            ));
            left.add(String.format(
                    Locale.ROOT,
                    "[Optim | Sodium Cull] Hi-Z=%d SubPx=%d / %d visited sections",
                    OffloadTelemetry.lastFrameHiZCulled,
                    OffloadTelemetry.lastFrameSubpixelCulled,
                    OffloadTelemetry.lastFrameVisibleSections
            ));
        } else {
            left.add(String.format(
                    Locale.ROOT,
                    "[Optim | Vanilla Mode] Greedy: %d -> %d quads (%.1f%% saved) | Cutout->Solid: %d",
                    OffloadTelemetry.TOTAL_RAW_FACES.get(),
                    OffloadTelemetry.TOTAL_GREEDY_QUADS.get(),
                    OffloadTelemetry.getQuadReductionPercent(),
                    OffloadTelemetry.TOTAL_CUTOUT_PROMOTED.get()
            ));
            left.add(String.format(
                    Locale.ROOT,
                    "[Optim | Frame Cull] Hi-Z=%d Cone=%d SubPx=%d / %d vis (Occ=%d, CPU %.2fms + Sort %.2fms)",
                    OffloadTelemetry.lastFrameHiZCulled,
                    OffloadTelemetry.lastFrameFaceConeCulled,
                    OffloadTelemetry.lastFrameSubpixelCulled,
                    OffloadTelemetry.lastFrameVisibleSections,
                    OffloadTelemetry.lastFrameOccludersRasterized,
                    OffloadTelemetry.lastFrameHiZMicros / 1000.0,
                    OffloadTelemetry.lastFrameSortMicros / 1000.0
            ));
        }
    }
}
