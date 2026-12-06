package com.optim.client;

import com.optim.config.ClientConfig;
import com.optim.stats.OffloadTelemetry;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;

import java.util.Locale;

/**
 * Registers client-side /optim commands for live toggling and benchmarking without restarting.
 */
public final class OffloadCommands {
    private OffloadCommands() {}

    public static void onRegisterClientCommands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(
                Commands.literal("optim")
                        .then(Commands.literal("status").executes(ctx -> {
                            String msg = String.format(
                                    Locale.ROOT,
                                    "[Optim] Greedy=%s (%.1f%% quads saved) | Hi-Z=%s (%d culled) | Sort=%s | CutoutPromote=%s (%d promoted) | Cone=%s | SubPx=%s",
                                    ClientConfig.ENABLE_GREEDY_MESHING.get(),
                                    OffloadTelemetry.getQuadReductionPercent(),
                                    ClientConfig.ENABLE_CPU_HIZ_CULLING.get(),
                                    OffloadTelemetry.lastFrameHiZCulled,
                                    ClientConfig.ENABLE_FRONT_TO_BACK_SORT.get(),
                                    ClientConfig.ENABLE_CUTOUT_PROMOTION.get(),
                                    OffloadTelemetry.TOTAL_CUTOUT_PROMOTED.get(),
                                    ClientConfig.ENABLE_FACE_CONE_CULLING.get(),
                                    ClientConfig.ENABLE_SUBPIXEL_CULLING.get()
                            );
                            ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
                            return 1;
                        }))
                        .then(Commands.literal("reload").executes(ctx -> {
                            OffloadTelemetry.reset();
                            Minecraft.getInstance().levelRenderer.allChanged();
                            ctx.getSource().sendSuccess(
                                    () -> Component.literal("[Optim] Triggered full chunk remesh and reset telemetry."),
                                    false
                            );
                            return 1;
                        }))
                        .then(Commands.literal("toggle")
                                .then(Commands.argument("feature", StringArgumentType.word())
                                        .executes(ctx -> {
                                            String feat = StringArgumentType.getString(ctx, "feature").toLowerCase(Locale.ROOT);
                                            boolean newVal;
                                            boolean needsRemesh = false;
                                            switch (feat) {
                                                case "greedy" -> {
                                                    newVal = !ClientConfig.ENABLE_GREEDY_MESHING.get();
                                                    ClientConfig.ENABLE_GREEDY_MESHING.set(newVal);
                                                    needsRemesh = true;
                                                }
                                                case "lod" -> {
                                                    newVal = !ClientConfig.ENABLE_DISTANCE_LOD_GREEDY.get();
                                                    ClientConfig.ENABLE_DISTANCE_LOD_GREEDY.set(newVal);
                                                    needsRemesh = true;
                                                }
                                                case "hiz" -> {
                                                    newVal = !ClientConfig.ENABLE_CPU_HIZ_CULLING.get();
                                                    ClientConfig.ENABLE_CPU_HIZ_CULLING.set(newVal);
                                                }
                                                case "sort" -> {
                                                    newVal = !ClientConfig.ENABLE_FRONT_TO_BACK_SORT.get();
                                                    ClientConfig.ENABLE_FRONT_TO_BACK_SORT.set(newVal);
                                                }
                                                case "cutout" -> {
                                                    newVal = !ClientConfig.ENABLE_CUTOUT_PROMOTION.get();
                                                    ClientConfig.ENABLE_CUTOUT_PROMOTION.set(newVal);
                                                    needsRemesh = true;
                                                }
                                                case "cone" -> {
                                                    newVal = !ClientConfig.ENABLE_FACE_CONE_CULLING.get();
                                                    ClientConfig.ENABLE_FACE_CONE_CULLING.set(newVal);
                                                }
                                                case "subpx" -> {
                                                    newVal = !ClientConfig.ENABLE_SUBPIXEL_CULLING.get();
                                                    ClientConfig.ENABLE_SUBPIXEL_CULLING.set(newVal);
                                                }
                                                default -> {
                                                    ctx.getSource().sendFailure(Component.literal(
                                                            "Unknown feature '" + feat + "'. Valid: greedy, lod, hiz, sort, cutout, cone, subpx"
                                                    ));
                                                    return 0;
                                                }
                                            }
                                            if (needsRemesh) {
                                                OffloadTelemetry.reset();
                                                Minecraft.getInstance().levelRenderer.allChanged();
                                            }
                                            boolean finalVal = newVal;
                                            ctx.getSource().sendSuccess(
                                                    () -> Component.literal("[Optim] " + feat + " -> " + finalVal),
                                                    false
                                            );
                                            return 1;
                                        })))
        );
    }
}
