package com.optim.stats;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Lock-free runtime telemetry tracking how much geometry and draw-call load
 * has been offloaded from the GPU onto the CPU.
 */
public final class OffloadTelemetry {
    // Cumulative chunk-meshing stats (updated on worker threads)
    public static final AtomicLong TOTAL_RAW_FACES = new AtomicLong();
    public static final AtomicLong TOTAL_GREEDY_QUADS = new AtomicLong();
    public static final AtomicLong TOTAL_CUTOUT_PROMOTED = new AtomicLong();
    public static final AtomicLong TOTAL_SECTIONS_COMPILED = new AtomicLong();

    // Per-frame render-thread culling stats
    public static volatile int lastFrameVisibleSections = 0;
    public static volatile int lastFrameHiZCulled = 0;
    public static volatile int lastFrameFaceConeCulled = 0;
    public static volatile int lastFrameSubpixelCulled = 0;
    public static volatile int lastFrameOccludersRasterized = 0;
    public static volatile long lastFrameHiZMicros = 0;
    public static volatile long lastFrameSortMicros = 0;

    private OffloadTelemetry() {}

    public static void recordSectionMesh(int rawFaces, int greedyQuads, int cutoutPromoted) {
        TOTAL_RAW_FACES.addAndGet(rawFaces);
        TOTAL_GREEDY_QUADS.addAndGet(greedyQuads);
        TOTAL_CUTOUT_PROMOTED.addAndGet(cutoutPromoted);
        TOTAL_SECTIONS_COMPILED.incrementAndGet();
    }

    public static double getQuadReductionPercent() {
        long raw = TOTAL_RAW_FACES.get();
        long greedy = TOTAL_GREEDY_QUADS.get();
        if (raw <= 0) return 0.0;
        return Math.max(0.0, (1.0 - ((double) greedy / (double) raw)) * 100.0);
    }

    public static void reset() {
        TOTAL_RAW_FACES.set(0);
        TOTAL_GREEDY_QUADS.set(0);
        TOTAL_CUTOUT_PROMOTED.set(0);
        TOTAL_SECTIONS_COMPILED.set(0);
    }
}
