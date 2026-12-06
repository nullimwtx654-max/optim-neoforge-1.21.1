package com.optim.sodium;

import com.optim.OptimMod;
import com.optim.cull.CpuHiZOcclusionCuller;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Zero-compile-dependency runtime bridge into Sodium 0.8.x's RenderSection & SectionCollector.
 * Caches MethodHandles on first call (~2 ns invocation overhead) and degrades gracefully if
 * a future Sodium update renames internal methods.
 */
public final class SodiumBridge {
    public static final CpuHiZOcclusionCuller SHARED_HIZ_CULLER = new CpuHiZOcclusionCuller();

    private static volatile boolean initialized = false;
    private static volatile boolean available = false;
    private static MethodHandle getChunkX;
    private static MethodHandle getChunkY;
    private static MethodHandle getChunkZ;

    private SodiumBridge() {}

    public static boolean resolveSectionCoords(Object renderSection, int[] outXYZ) {
        if (renderSection == null) return false;
        if (!initialized) {
            initHandles(renderSection.getClass());
        }
        if (!available) return false;

        try {
            outXYZ[0] = (int) getChunkX.invoke(renderSection);
            outXYZ[1] = (int) getChunkY.invoke(renderSection);
            outXYZ[2] = (int) getChunkZ.invoke(renderSection);
            return true;
        } catch (Throwable t) {
            available = false;
            OptimMod.LOGGER.warn("[Optim] Failed reading Sodium RenderSection coords; disabling Sodium Hi-Z hook", t);
            return false;
        }
    }

    private static synchronized void initHandles(Class<?> sectionClass) {
        if (initialized) return;
        try {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            MethodType intGetter = MethodType.methodType(int.class);
            getChunkX = lookup.findVirtual(sectionClass, "getChunkX", intGetter);
            getChunkY = lookup.findVirtual(sectionClass, "getChunkY", intGetter);
            getChunkZ = lookup.findVirtual(sectionClass, "getChunkZ", intGetter);
            available = true;
            OptimMod.LOGGER.info("[Optim] Bound Sodium 0.8.x RenderSection MethodHandles cleanly ({})", sectionClass.getName());
        } catch (Throwable t) {
            available = false;
            OptimMod.LOGGER.warn("[Optim] Could not bind Sodium RenderSection getters on {}; Sodium Hi-Z hook disabled", sectionClass.getName(), t);
        } finally {
            initialized = true;
        }
    }
}
