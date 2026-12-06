package com.optim.cull;

import com.optim.stats.OffloadTelemetry;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.BlockPos;

import java.util.Arrays;

/**
 * Zero-allocation O(N) 64-Bucket Counting Sort that orders visible chunk sections
 * strictly front-to-back on the CPU before GPU draw submission.
 *
 * Why this shifts load off weak/mobile GPUs:
 *  - Tile-based GPUs (Mali, Adreno, PowerVR) and weak iGPUs waste huge fragment bandwidth
 *    when opaque chunks draw back-to-front.
 *  - Strict front-to-back order maximizes hardware Early-Z / Forward Pixel Kill (FPK)
 *    for solid() and cutoutMipped(), while vanilla's reverse iteration for translucent()
 *    simultaneously receives near-optimal back-to-front ordering!
 */
public final class CpuFrontToBackSorter {
    private static final int NUM_BUCKETS = 64;
    private static final int MAX_BUCKET = NUM_BUCKETS - 1;

    private final int[] counts = new int[NUM_BUCKETS];
    private final int[] offsets = new int[NUM_BUCKETS];
    private int[] sectionBuckets = new int[2048];
    private SectionRenderDispatcher.RenderSection[] scratch = new SectionRenderDispatcher.RenderSection[2048];

    public void sortFrontToBack(
            ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections,
            double camX, double camY, double camZ
    ) {
        int n = visibleSections.size();
        if (n <= 1) {
            OffloadTelemetry.lastFrameSortMicros = 0;
            return;
        }

        long startNs = System.nanoTime();
        ensureCapacity(n);
        Arrays.fill(counts, 0);

        // Pass 1: Compute quantized distance bucket for each section in O(N)
        // Uses fast sqrt-free log-linear mapping: bucket = clamp((int)(distSq / 1024.0), 0, 63)
        // Bucket 0 = 0..32 blocks, Bucket 1 = 32..45 blocks, ..., Bucket 63 = 256+ blocks
        for (int i = 0; i < n; i++) {
            SectionRenderDispatcher.RenderSection sec = visibleSections.get(i);
            BlockPos o = sec.getOrigin();
            double dx = (o.getX() + 8.0) - camX;
            double dy = (o.getY() + 8.0) - camY;
            double dz = (o.getZ() + 8.0) - camZ;
            double distSq = dx * dx + dy * dy + dz * dz;

            int bucket = (int) (distSq * (1.0 / 1024.0));
            if (bucket < 0) bucket = 0;
            else if (bucket > MAX_BUCKET) bucket = MAX_BUCKET;

            sectionBuckets[i] = bucket;
            counts[bucket]++;
        }

        // Pass 2: Prefix sums
        int sum = 0;
        for (int b = 0; b < NUM_BUCKETS; b++) {
            offsets[b] = sum;
            sum += counts[b];
        }

        // Pass 3: Scatter into scratch array in front-to-back order
        for (int i = 0; i < n; i++) {
            int pos = offsets[sectionBuckets[i]]++;
            scratch[pos] = visibleSections.get(i);
        }

        // Pass 4: Copy back into visibleSections in-place
        for (int i = 0; i < n; i++) {
            visibleSections.set(i, scratch[i]);
            scratch[i] = null; // Avoid retaining stale references
        }

        OffloadTelemetry.lastFrameSortMicros = (System.nanoTime() - startNs) / 1000L;
    }

    private void ensureCapacity(int n) {
        if (sectionBuckets.length < n) {
            int newCap = Math.max(n, sectionBuckets.length << 1);
            sectionBuckets = new int[newCap];
            scratch = new SectionRenderDispatcher.RenderSection[newCap];
        }
    }
}
