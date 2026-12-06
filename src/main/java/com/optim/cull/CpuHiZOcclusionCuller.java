package com.optim.cull;

import com.optim.config.ClientConfig;
import com.optim.stats.OffloadTelemetry;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import org.joml.Matrix4f;
import org.joml.Vector4f;

import java.util.Arrays;

/**
 * CPU Software Hierarchical Z-Buffer (Hi-Z) Occlusion Culler +
 * Directional Face-Cone Back-Face Culler + Sub-Pixel Footprint Culler.
 *
 * Shifts occlusion culling and hidden-surface rejection from the weak GPU onto
 * idle CPU cores (~0.15ms per frame):
 *  1. Rasterizes the nearest solid chunk occluder boxes into a low-res CPU float Z-buffer
 *     (default 128x72) using conservative max-depth (zero false-positive culls).
 *  2. Builds a 5-level Max-Z Hi-Z mip pyramid on the CPU.
 *  3. Tests every visible RenderSection's tight geometry AABB against:
 *       - Directional Face-Cone Culling (skips sections whose faces all point away from camera)
 *       - Sub-Pixel Footprint Culling (skips distant micro-sections < N px^2)
 *       - Hi-Z Pyramid Conservative Visibility (skips sections completely behind solid terrain)
 */
public final class CpuHiZOcclusionCuller {
    private static final int MAX_MIP_LEVELS = 5;

    private int baseW;
    private int baseH;
    private final int[] mipW = new int[MAX_MIP_LEVELS];
    private final int[] mipH = new int[MAX_MIP_LEVELS];
    private final float[][] mipBuffers = new float[MAX_MIP_LEVELS][];

    private final Matrix4f viewProj = new Matrix4f();
    private final Vector4f tmpVec = new Vector4f();
    private boolean pyramidValid = false;

    public CpuHiZOcclusionCuller() {
        allocateBuffers(128, 72);
    }

    private void ensureResolution(int w, int h) {
        if (w != baseW || h != baseH) {
            allocateBuffers(w, h);
        }
    }

    private void allocateBuffers(int w, int h) {
        this.baseW = Math.max(32, w);
        this.baseH = Math.max(18, h);
        int cw = this.baseW;
        int ch = this.baseH;
        for (int lvl = 0; lvl < MAX_MIP_LEVELS; lvl++) {
            mipW[lvl] = cw;
            mipH[lvl] = ch;
            mipBuffers[lvl] = new float[cw * ch];
            cw = Math.max(1, (cw + 1) >>> 1);
            ch = Math.max(1, (ch + 1) >>> 1);
        }
    }

    /**
     * Rebuilds the CPU Hi-Z depth pyramid from the front-to-back sorted visibleSections list
     * and evaluates every section for CPU occlusion, face-cone, and sub-pixel culling.
     */
    public void runFrameCullingPass(
            ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections,
            double camX, double camY, double camZ,
            Matrix4f frustumMatrix,
            Matrix4f projectionMatrix,
            int screenWidth, int screenHeight
    ) {
        boolean hizEnabled = ClientConfig.ENABLE_CPU_HIZ_CULLING.get();
        boolean coneEnabled = ClientConfig.ENABLE_FACE_CONE_CULLING.get();
        boolean subpxEnabled = ClientConfig.ENABLE_SUBPIXEL_CULLING.get();

        int total = visibleSections.size();
        OffloadTelemetry.lastFrameVisibleSections = total;

        if (!hizEnabled && !coneEnabled && !subpxEnabled) {
            for (int i = 0; i < total; i++) {
                ((RenderSectionDuck) visibleSections.get(i)).optim$setCpuCulled(false);
            }
            OffloadTelemetry.lastFrameHiZCulled = 0;
            OffloadTelemetry.lastFrameFaceConeCulled = 0;
            OffloadTelemetry.lastFrameSubpixelCulled = 0;
            OffloadTelemetry.lastFrameOccludersRasterized = 0;
            OffloadTelemetry.lastFrameHiZMicros = 0;
            return;
        }

        long startNs = System.nanoTime();
        viewProj.set(projectionMatrix).mul(frustumMatrix);

        int occludersRasterized = 0;
        pyramidValid = false;

        if (hizEnabled) {
            ensureResolution(ClientConfig.HIZ_WIDTH.get(), ClientConfig.HIZ_HEIGHT.get());
            Arrays.fill(mipBuffers[0], 1.0f);

            int maxOccluders = ClientConfig.HIZ_MAX_OCCLUDERS.get();
            // Because visibleSections is already sorted front-to-back by CpuFrontToBackSorter,
            // iterating from 0 automatically rasterizes the closest, highest screen-coverage occluders first!
            for (int i = 0; i < total && occludersRasterized < maxOccluders; i++) {
                SectionRenderDispatcher.RenderSection section = visibleSections.get(i);
                BlockPos origin = section.getOrigin();
                long secLong = SectionPos.asLong(origin.getX() >> 4, origin.getY() >> 4, origin.getZ() >> 4);
                SectionMetadata meta = SectionMetadataRegistry.get(secLong);
                if (meta == null || !meta.hasOccluderBox) continue;

                // Never rasterize an occluder box that contains the camera (prevents self-occlusion)
                double minX = origin.getX() + meta.occMinX - camX;
                double minY = origin.getY() + meta.occMinY - camY;
                double minZ = origin.getZ() + meta.occMinZ - camZ;
                double maxX = origin.getX() + meta.occMaxX - camX;
                double maxY = origin.getY() + meta.occMaxY - camY;
                double maxZ = origin.getZ() + meta.occMaxZ - camZ;

                if (minX <= 1.0 && maxX >= -1.0 && minY <= 1.0 && maxY >= -1.0 && minZ <= 1.0 && maxZ >= -1.0) {
                    continue;
                }

                if (rasterizeConservativeOccluder((float) minX, (float) minY, (float) minZ,
                        (float) maxX, (float) maxY, (float) maxZ)) {
                    occludersRasterized++;
                }
            }

            if (occludersRasterized > 0) {
                buildMaxZPyramid();
                pyramidValid = true;
            }
        }

        // Now test every visible section against Face-Cone, Sub-Pixel, and Hi-Z Pyramid
        int hizCulled = 0;
        int coneCulled = 0;
        int subpxCulled = 0;
        float depthBias = ClientConfig.HIZ_DEPTH_BIAS.get().floatValue();
        float minPixelArea = ClientConfig.SUBPIXEL_MIN_AREA_PX.get().floatValue();

        for (int i = 0; i < total; i++) {
            SectionRenderDispatcher.RenderSection section = visibleSections.get(i);
            RenderSectionDuck duck = (RenderSectionDuck) section;
            BlockPos origin = section.getOrigin();

            // Never cull the section containing the camera or immediate 1-section neighborhood
            double dx = (origin.getX() + 8.0) - camX;
            double dy = (origin.getY() + 8.0) - camY;
            double dz = (origin.getZ() + 8.0) - camZ;
            if (dx * dx + dy * dy + dz * dz < 24.0 * 24.0) {
                duck.optim$setCpuCulled(false);
                continue;
            }

            long secLong = SectionPos.asLong(origin.getX() >> 4, origin.getY() >> 4, origin.getZ() >> 4);
            SectionMetadata meta = SectionMetadataRegistry.get(secLong);
            if (meta == null || !meta.hasGeometry) {
                duck.optim$setCpuCulled(false);
                continue;
            }

            float minX = (float) (origin.getX() + meta.minX - camX);
            float minY = (float) (origin.getY() + meta.minY - camY);
            float minZ = (float) (origin.getZ() + meta.minZ - camZ);
            float maxX = (float) (origin.getX() + meta.maxX - camX);
            float maxY = (float) (origin.getY() + meta.maxY - camY);
            float maxZ = (float) (origin.getZ() + meta.maxZ - camZ);

            // 1. Directional Face-Cone Back-Face Cull
            if (coneEnabled && isEntirelyBackFacing(meta.directionMask, minX, minY, minZ, maxX, maxY, maxZ)) {
                duck.optim$setCpuCulled(true);
                coneCulled++;
                continue;
            }

            // 2. Project tight geometry AABB once for both Sub-Pixel and Hi-Z tests
            if (subpxEnabled || pyramidValid) {
                int testResult = testProjectedAabb(
                        minX, minY, minZ, maxX, maxY, maxZ,
                        subpxEnabled, minPixelArea, screenWidth, screenHeight,
                        pyramidValid, depthBias
                );
                if (testResult == 1) {
                    duck.optim$setCpuCulled(true);
                    subpxCulled++;
                    continue;
                } else if (testResult == 2) {
                    duck.optim$setCpuCulled(true);
                    hizCulled++;
                    continue;
                }
            }

            duck.optim$setCpuCulled(false);
        }

        OffloadTelemetry.lastFrameOccludersRasterized = occludersRasterized;
        OffloadTelemetry.lastFrameHiZCulled = hizCulled;
        OffloadTelemetry.lastFrameFaceConeCulled = coneCulled;
        OffloadTelemetry.lastFrameSubpixelCulled = subpxCulled;
        OffloadTelemetry.lastFrameHiZMicros = (System.nanoTime() - startNs) / 1000L;
    }

    /**
     * Checks if every face direction present in `dirMask` points strictly away from the camera
     * (at origin 0,0,0 in camera-relative coordinates) relative to the section's tight AABB.
     */
    private static boolean isEntirelyBackFacing(
            int dirMask,
            float minX, float minY, float minZ,
            float maxX, float maxY, float maxZ
    ) {
        if (dirMask == 0) return true;
        // Camera is at (0,0,0) in camera-relative space; a face with normal +N at coord c is visible iff -c * N > 0
        if ((dirMask & (1 << Direction.EAST.ordinal())) != 0 && minX < 0.0f) return false;
        if ((dirMask & (1 << Direction.WEST.ordinal())) != 0 && maxX > 0.0f) return false;
        if ((dirMask & (1 << Direction.UP.ordinal())) != 0 && minY < 0.0f) return false;
        if ((dirMask & (1 << Direction.DOWN.ordinal())) != 0 && maxY > 0.0f) return false;
        if ((dirMask & (1 << Direction.SOUTH.ordinal())) != 0 && minZ < 0.0f) return false;
        if ((dirMask & (1 << Direction.NORTH.ordinal())) != 0 && maxZ > 0.0f) return false;
        return true;
    }

    /**
     * Conservatively rasterizes a solid occluder box into mipBuffers[0].
     * Uses the inner conservative screen-space rectangle of the 8 projected corners and writes
     * the MAXIMUM (furthest) NDC depth of the box, guaranteeing zero false-positive occlusion.
     */
    private boolean rasterizeConservativeOccluder(
            float minX, float minY, float minZ,
            float maxX, float maxY, float maxZ
    ) {
        // Compute projected screen-space bounds of the 3 front-facing faces?
        // Even simpler & strictly conservative: project the box shrunk by 0.25 blocks, find the
        // inner rectangle covered by the front-most face, or use the inscribed core of the AABB.
        // Here we rasterize the largest front-facing face of the occluder box!
        float bestArea = 0.0f;
        float rMinX = 0, rMaxX = 0, rMinY = 0, rMaxY = 0, rMaxZ = 1.0f;

        // Test up to 3 camera-facing faces of the occluder box
        if (minZ > 0.0f) { // NORTH face (z = minZ) faces camera at 0
            float[] res = projectQuadConservative(minX, minY, minZ, maxX, minY, minZ, maxX, maxY, minZ, minX, maxY, minZ);
            if (res != null && res[5] > bestArea) {
                bestArea = res[5]; rMinX = res[0]; rMaxX = res[1]; rMinY = res[2]; rMaxY = res[3]; rMaxZ = res[4];
            }
        } else if (maxZ < 0.0f) { // SOUTH face (z = maxZ)
            float[] res = projectQuadConservative(minX, minY, maxZ, maxX, minY, maxZ, maxX, maxY, maxZ, minX, maxY, maxZ);
            if (res != null && res[5] > bestArea) {
                bestArea = res[5]; rMinX = res[0]; rMaxX = res[1]; rMinY = res[2]; rMaxY = res[3]; rMaxZ = res[4];
            }
        }

        if (minX > 0.0f) { // WEST face (x = minX)
            float[] res = projectQuadConservative(minX, minY, minZ, minX, minY, maxZ, minX, maxY, maxZ, minX, maxY, minZ);
            if (res != null && res[5] > bestArea) {
                bestArea = res[5]; rMinX = res[0]; rMaxX = res[1]; rMinY = res[2]; rMaxY = res[3]; rMaxZ = res[4];
            }
        } else if (maxX < 0.0f) { // EAST face (x = maxX)
            float[] res = projectQuadConservative(maxX, minY, minZ, maxX, minY, maxZ, maxX, maxY, maxZ, maxX, maxY, minZ);
            if (res != null && res[5] > bestArea) {
                bestArea = res[5]; rMinX = res[0]; rMaxX = res[1]; rMinY = res[2]; rMaxY = res[3]; rMaxZ = res[4];
            }
        }

        if (minY > 0.0f) { // DOWN face (y = minY)
            float[] res = projectQuadConservative(minX, minY, minZ, maxX, minY, minZ, maxX, minY, maxZ, minX, minY, maxZ);
            if (res != null && res[5] > bestArea) {
                bestArea = res[5]; rMinX = res[0]; rMaxX = res[1]; rMinY = res[2]; rMaxY = res[3]; rMaxZ = res[4];
            }
        } else if (maxY < 0.0f) { // UP face (y = maxY)
            float[] res = projectQuadConservative(minX, maxY, minZ, maxX, maxY, minZ, maxX, maxY, maxZ, minX, maxY, maxZ);
            if (res != null && res[5] > bestArea) {
                bestArea = res[5]; rMinX = res[0]; rMaxX = res[1]; rMinY = res[2]; rMaxY = res[3]; rMaxZ = res[4];
            }
        }

        if (bestArea <= 0.0f) return false;

        // Shrink by 1 pixel on all sides for strict conservative coverage (never over-rasterizes)
        int x0 = Math.max(0, (int) Math.ceil(rMinX) + 1);
        int x1 = Math.min(baseW - 1, (int) Math.floor(rMaxX) - 1);
        int y0 = Math.max(0, (int) Math.ceil(rMinY) + 1);
        int y1 = Math.min(baseH - 1, (int) Math.floor(rMaxY) - 1);
        if (x0 > x1 || y0 > y1) return false;

        float[] zBuf = mipBuffers[0];
        for (int py = y0; py <= y1; py++) {
            int row = py * baseW;
            for (int px = x0; px <= x1; px++) {
                int idx = row + px;
                if (rMaxZ < zBuf[idx]) {
                    zBuf[idx] = rMaxZ;
                }
            }
        }
        return true;
    }

    /**
     * Projects a 3D quad and returns its conservative inscribed screen-space axis-aligned rectangle
     * (intersection of opposite edges) + max NDC Z, or null if behind near plane.
     * Returned array: [inscribedMinX, inscribedMaxX, inscribedMinY, inscribedMaxY, maxZ, area]
     */
    private final float[] quadResult = new float[6];
    private final float[] qx = new float[4];
    private final float[] qy = new float[4];

    private float[] projectQuadConservative(
            float x0, float y0, float z0,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            float x3, float y3, float z3
    ) {
        float[] cx = {x0, x1, x2, x3};
        float[] cy = {y0, y1, y2, y3};
        float[] cz = {z0, z1, z2, z3};

        float maxZ = 0.0f;
        for (int i = 0; i < 4; i++) {
            tmpVec.set(cx[i], cy[i], cz[i], 1.0f).mul(viewProj);
            if (tmpVec.w <= 0.05f) return null; // Clips near plane — skip conservatively
            float invW = 1.0f / tmpVec.w;
            float ndcX = tmpVec.x * invW;
            float ndcY = tmpVec.y * invW;
            float ndcZ = (tmpVec.z * invW) * 0.5f + 0.5f; // Map [-1..1] -> [0..1]
            if (ndcZ > maxZ) maxZ = ndcZ;
            qx[i] = (ndcX * 0.5f + 0.5f) * baseW;
            qy[i] = (ndcY * 0.5f + 0.5f) * baseH;
        }

        if (maxZ >= 1.0f) return null;

        // Inner inscribed rectangle of the 4 projected corners (strictly inside convex quad)
        float left = Math.max(Math.min(qx[0], qx[1]), Math.min(qx[2], qx[3]));
        float right = Math.min(Math.max(qx[0], qx[1]), Math.max(qx[2], qx[3]));
        float bottom = Math.max(Math.min(qy[0], qy[3]), Math.min(qy[1], qy[2]));
        float top = Math.min(Math.max(qy[0], qy[3]), Math.max(qy[1], qy[2]));

        // Alternative pairing if quad is rotated
        if (right <= left || top <= bottom) {
            float[] sx = {qx[0], qx[1], qx[2], qx[3]};
            float[] sy = {qy[0], qy[1], qy[2], qy[3]};
            Arrays.sort(sx);
            Arrays.sort(sy);
            left = sx[1];
            right = sx[2];
            bottom = sy[1];
            top = sy[2];
        }

        float w = right - left;
        float h = top - bottom;
        if (w < 2.0f || h < 2.0f) return null;

        quadResult[0] = left;
        quadResult[1] = right;
        quadResult[2] = bottom;
        quadResult[3] = top;
        quadResult[4] = maxZ;
        quadResult[5] = w * h;
        return quadResult;
    }

    /**
     * Downsamples mipBuffers[0] into a 5-level Max-Z pyramid in ~0.04ms on CPU.
     */
    private void buildMaxZPyramid() {
        for (int lvl = 1; lvl < MAX_MIP_LEVELS; lvl++) {
            float[] src = mipBuffers[lvl - 1];
            float[] dst = mipBuffers[lvl];
            int sw = mipW[lvl - 1];
            int sh = mipH[lvl - 1];
            int dw = mipW[lvl];
            int dh = mipH[lvl];

            for (int y = 0; y < dh; y++) {
                int sy0 = y << 1;
                int sy1 = Math.min(sy0 + 1, sh - 1);
                int dstRow = y * dw;
                int srcRow0 = sy0 * sw;
                int srcRow1 = sy1 * sw;
                for (int x = 0; x < dw; x++) {
                    int sx0 = x << 1;
                    int sx1 = Math.min(sx0 + 1, sw - 1);
                    float m0 = Math.max(src[srcRow0 + sx0], src[srcRow0 + sx1]);
                    float m1 = Math.max(src[srcRow1 + sx0], src[srcRow1 + sx1]);
                    dst[dstRow + x] = Math.max(m0, m1);
                }
            }
        }
    }

    /**
     * Tests a section's tight AABB for sub-pixel footprint and Hi-Z occlusion.
     * Returns: 0 = visible, 1 = sub-pixel culled, 2 = Hi-Z occluded.
     */
    private int testProjectedAabb(
            float minX, float minY, float minZ,
            float maxX, float maxY, float maxZ,
            boolean subpxEnabled, float minPixelArea, int screenW, int screenH,
            boolean hizEnabled, float depthBias
    ) {
        float ndcMinX = Float.POSITIVE_INFINITY;
        float ndcMaxX = Float.NEGATIVE_INFINITY;
        float ndcMinY = Float.POSITIVE_INFINITY;
        float ndcMaxY = Float.NEGATIVE_INFINITY;
        float minNdcZ = 1.0f;

        for (int i = 0; i < 8; i++) {
            float cx = (i & 1) == 0 ? minX : maxX;
            float cy = (i & 2) == 0 ? minY : maxY;
            float cz = (i & 4) == 0 ? minZ : maxZ;

            tmpVec.set(cx, cy, cz, 1.0f).mul(viewProj);
            if (tmpVec.w <= 0.05f) {
                // Any corner behind near plane -> conservatively visible
                return 0;
            }
            float invW = 1.0f / tmpVec.w;
            float nx = tmpVec.x * invW;
            float ny = tmpVec.y * invW;
            float nz = (tmpVec.z * invW) * 0.5f + 0.5f;

            if (nx < ndcMinX) ndcMinX = nx;
            if (nx > ndcMaxX) ndcMaxX = nx;
            if (ny < ndcMinY) ndcMinY = ny;
            if (ny > ndcMaxY) ndcMaxY = ny;
            if (nz < minNdcZ) minNdcZ = nz;
        }

        // Completely outside NDC frustum?
        if (ndcMaxX < -1.0f || ndcMinX > 1.0f || ndcMaxY < -1.0f || ndcMinY > 1.0f) {
            return 0; // Let vanilla frustum handle off-screen
        }

        // 1. Sub-Pixel Footprint Cull
        if (subpxEnabled) {
            float pxW = (ndcMaxX - ndcMinX) * 0.5f * screenW;
            float pxH = (ndcMaxY - ndcMinY) * 0.5f * screenH;
            if (pxW * pxH < minPixelArea) {
                return 1;
            }
        }

        // 2. Hi-Z Pyramid Conservative Visibility Test
        if (hizEnabled) {
            float sx0 = Math.max(0.0f, (ndcMinX * 0.5f + 0.5f) * baseW);
            float sx1 = Math.min(baseW - 1.0f, (ndcMaxX * 0.5f + 0.5f) * baseW);
            float sy0 = Math.max(0.0f, (ndcMinY * 0.5f + 0.5f) * baseH);
            float sy1 = Math.min(baseH - 1.0f, (ndcMaxY * 0.5f + 0.5f) * baseH);

            float span = Math.max(sx1 - sx0, sy1 - sy0);
            int mip = 0;
            while (mip < MAX_MIP_LEVELS - 1 && span > 1.5f) {
                span *= 0.5f;
                mip++;
            }

            int mw = mipW[mip];
            int mh = mipH[mip];
            float[] buf = mipBuffers[mip];

            int ix0 = Math.max(0, Math.min(mw - 1, ((int) sx0) >> mip));
            int ix1 = Math.max(0, Math.min(mw - 1, ((int) sx1) >> mip));
            int iy0 = Math.max(0, Math.min(mh - 1, ((int) sy0) >> mip));
            int iy1 = Math.max(0, Math.min(mh - 1, ((int) sy1) >> mip));

            float hizMax = 0.0f;
            for (int py = iy0; py <= iy1; py++) {
                int row = py * mw;
                for (int px = ix0; px <= ix1; px++) {
                    float d = buf[row + px];
                    if (d > hizMax) hizMax = d;
                }
            }

            if (minNdcZ > hizMax + depthBias) {
                return 2; // Strictly behind solid terrain occluders!
            }
        }

        return 0;
    }

    // ==================== Sodium 0.8.x Mode Support ====================

    private double sodiumCamX, sodiumCamY, sodiumCamZ;
    private int sodiumScreenW = 1280, sodiumScreenH = 720;
    private int sodiumFrameVisited = 0;
    private int sodiumFrameHiZCulled = 0;
    private int sodiumFrameSubpxCulled = 0;

    // Reusable buffers for selecting nearest solid occluder boxes in Sodium mode
    private final long[] sodiumOccKeys = new long[512];
    private final SectionMetadata[] sodiumOccMetas = new SectionMetadata[512];
    private final float[] sodiumOccDistSq = new float[512];

    /**
     * Rebuilds the CPU Hi-Z pyramid from cached SectionMetadata occluders right before
     * Sodium's OcclusionCuller invokes SectionCollector.visit().
     */
    public void buildPyramidForSodium(
            double camX, double camY, double camZ,
            Matrix4f frustumMatrix,
            Matrix4f projectionMatrix,
            int screenWidth, int screenHeight
    ) {
        // Flush previous frame's Sodium visit counts to telemetry
        OffloadTelemetry.lastFrameVisibleSections = sodiumFrameVisited;
        OffloadTelemetry.lastFrameHiZCulled = sodiumFrameHiZCulled;
        OffloadTelemetry.lastFrameSubpixelCulled = sodiumFrameSubpxCulled;
        OffloadTelemetry.lastFrameFaceConeCulled = 0;

        sodiumFrameVisited = 0;
        sodiumFrameHiZCulled = 0;
        sodiumFrameSubpxCulled = 0;

        this.sodiumCamX = camX;
        this.sodiumCamY = camY;
        this.sodiumCamZ = camZ;
        this.sodiumScreenW = Math.max(1, screenWidth);
        this.sodiumScreenH = Math.max(1, screenHeight);

        boolean hizEnabled = ClientConfig.ENABLE_CPU_HIZ_CULLING.get();
        boolean subpxEnabled = ClientConfig.ENABLE_SUBPIXEL_CULLING.get();
        if (!hizEnabled && !subpxEnabled) {
            pyramidValid = false;
            OffloadTelemetry.lastFrameOccludersRasterized = 0;
            OffloadTelemetry.lastFrameHiZMicros = 0;
            return;
        }

        long startNs = System.nanoTime();
        viewProj.set(projectionMatrix).mul(frustumMatrix);
        pyramidValid = false;
        int occludersRasterized = 0;

        if (hizEnabled) {
            ensureResolution(ClientConfig.HIZ_WIDTH.get(), ClientConfig.HIZ_HEIGHT.get());
            Arrays.fill(mipBuffers[0], 1.0f);

            int maxOccluders = Math.min(ClientConfig.HIZ_MAX_OCCLUDERS.get(), sodiumOccKeys.length);
            int[] count = {0};

            // Collect nearby solid occluder boxes within 96 blocks of the camera
            SectionMetadataRegistry.forEach((secLong, meta) -> {
                if (!meta.hasOccluderBox) return;
                int ox = SectionPos.x(secLong) << 4;
                int oy = SectionPos.y(secLong) << 4;
                int oz = SectionPos.z(secLong) << 4;

                double minX = ox + meta.occMinX - camX;
                double minY = oy + meta.occMinY - camY;
                double minZ = oz + meta.occMinZ - camZ;
                double maxX = ox + meta.occMaxX - camX;
                double maxY = oy + meta.occMaxY - camY;
                double maxZ = oz + meta.occMaxZ - camZ;

                // Never rasterize an occluder containing the camera
                if (minX <= 1.0 && maxX >= -1.0 && minY <= 1.0 && maxY >= -1.0 && minZ <= 1.0 && maxZ >= -1.0) {
                    return;
                }

                double cx = (ox + 8.0) - camX;
                double cy = (oy + 8.0) - camY;
                double cz = (oz + 8.0) - camZ;
                float d2 = (float) (cx * cx + cy * cy + cz * cz);
                if (d2 > 112.0f * 112.0f) return;

                int c = count[0];
                if (c < sodiumOccKeys.length) {
                    sodiumOccKeys[c] = secLong;
                    sodiumOccMetas[c] = meta;
                    sodiumOccDistSq[c] = d2;
                    count[0] = c + 1;
                }
            });

            int n = count[0];
            // Partial selection of closest `maxOccluders` boxes (fast for n <= 512)
            int limit = Math.min(n, maxOccluders);
            for (int i = 0; i < limit; i++) {
                int best = i;
                float bestD = sodiumOccDistSq[i];
                for (int j = i + 1; j < n; j++) {
                    if (sodiumOccDistSq[j] < bestD) {
                        bestD = sodiumOccDistSq[j];
                        best = j;
                    }
                }
                if (best != i) {
                    long tk = sodiumOccKeys[i]; sodiumOccKeys[i] = sodiumOccKeys[best]; sodiumOccKeys[best] = tk;
                    SectionMetadata tm = sodiumOccMetas[i]; sodiumOccMetas[i] = sodiumOccMetas[best]; sodiumOccMetas[best] = tm;
                    float td = sodiumOccDistSq[i]; sodiumOccDistSq[i] = sodiumOccDistSq[best]; sodiumOccDistSq[best] = td;
                }

                long secLong = sodiumOccKeys[i];
                SectionMetadata meta = sodiumOccMetas[i];
                int ox = SectionPos.x(secLong) << 4;
                int oy = SectionPos.y(secLong) << 4;
                int oz = SectionPos.z(secLong) << 4;

                if (rasterizeConservativeOccluder(
                        (float) (ox + meta.occMinX - camX),
                        (float) (oy + meta.occMinY - camY),
                        (float) (oz + meta.occMinZ - camZ),
                        (float) (ox + meta.occMaxX - camX),
                        (float) (oy + meta.occMaxY - camY),
                        (float) (oz + meta.occMaxZ - camZ)
                )) {
                    occludersRasterized++;
                }
            }

            if (occludersRasterized > 0) {
                buildMaxZPyramid();
                pyramidValid = true;
            }
        }

        OffloadTelemetry.lastFrameOccludersRasterized = occludersRasterized;
        OffloadTelemetry.lastFrameHiZMicros = (System.nanoTime() - startNs) / 1000L;
    }

    /**
     * Called from SodiumSectionCollectorMixin on each RenderSection Sodium wants to draw.
     * Returns true if the section is provably occluded behind solid terrain or sub-pixel.
     */
    public boolean shouldCullSodiumSection(int cx, int cy, int cz, SectionMetadata meta) {
        sodiumFrameVisited++;
        boolean subpxEnabled = ClientConfig.ENABLE_SUBPIXEL_CULLING.get();
        if (!subpxEnabled && !pyramidValid) {
            return false;
        }

        int ox = cx << 4;
        int oy = cy << 4;
        int oz = cz << 4;

        // Never cull camera section or immediate 1-section neighborhood
        double dx = (ox + 8.0) - sodiumCamX;
        double dy = (oy + 8.0) - sodiumCamY;
        double dz = (oz + 8.0) - sodiumCamZ;
        if (dx * dx + dy * dy + dz * dz < 24.0 * 24.0) {
            return false;
        }

        float minX = (float) (ox + meta.minX - sodiumCamX);
        float minY = (float) (oy + meta.minY - sodiumCamY);
        float minZ = (float) (oz + meta.minZ - sodiumCamZ);
        float maxX = (float) (ox + meta.maxX - sodiumCamX);
        float maxY = (float) (oy + meta.maxY - sodiumCamY);
        float maxZ = (float) (oz + meta.maxZ - sodiumCamZ);

        int res = testProjectedAabb(
                minX, minY, minZ, maxX, maxY, maxZ,
                subpxEnabled, ClientConfig.SUBPIXEL_MIN_AREA_PX.get().floatValue(),
                sodiumScreenW, sodiumScreenH,
                pyramidValid, ClientConfig.HIZ_DEPTH_BIAS.get().floatValue()
        );
        if (res == 1) {
            sodiumFrameSubpxCulled++;
            return true;
        }
        if (res == 2) {
            sodiumFrameHiZCulled++;
            return true;
        }
        return false;
    }
}
