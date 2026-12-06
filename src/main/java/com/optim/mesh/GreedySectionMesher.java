package com.optim.mesh;

import com.optim.atlas.SpriteAnalysisCache;
import com.optim.atlas.SpriteAnalysisCache.SpriteMetrics;
import com.optim.config.ClientConfig;
import com.optim.cull.SectionMetadata;
import com.optim.cull.SectionMetadataRegistry;
import com.optim.stats.OffloadTelemetry;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.chunk.RenderChunkRegion;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.ChunkRenderTypeSet;
import net.neoforged.neoforge.client.model.data.ModelData;

import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

/**
 * Atlas-Safe 2D Bitmask Greedy Mesher + Cutout-to-Opaque Promoter + Section Metadata Extractor.
 *
 * Two-phase design called synchronously on each background chunk worker thread from SectionCompilerMixin:
 *  Phase 1 (prepareSection):
 *    - Scans the 16x16x16 section into flat primitive arrays & caches 18x18x18 packed lightmap.
 *    - Classifies greedy-eligible full-cube blocks (lossless uniform-variance sprites at ALL distances,
 *      distant LOD full-cube blocks, and dense/distant cutout-promoted leaves).
 *    - Extracts the Largest Inscribed Solid Occluder Box for CPU Hi-Z occlusion culling.
 *  Phase 2 (emitPreparedGreedyMesh):
 *    - Sweeps all 6 cardinal directions with exact 2D greedy rectangle packing (up to 16x16 blocks/quad).
 *    - Emits CCW-wound quads into RenderType.solid() using center-texel UV (zero atlas bleeding,
 *      100% compatible with vanilla shaders & mobile/LTW/Zink renderers).
 *    - Publishes Tight Geometry AABB + 6-bit Directional Face Mask + Occluder Box to SectionMetadataRegistry.
 */
public final class GreedySectionMesher {
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final float[] DIRECTION_SHADE = {
            0.5f, // DOWN
            1.0f, // UP
            0.8f, // NORTH
            0.8f, // SOUTH
            0.6f, // WEST
            0.6f  // EAST
    };

    private static final ThreadLocal<Scratchpad> SCRATCH = ThreadLocal.withInitial(Scratchpad::new);

    private static final class Scratchpad {
        final BlockState[] states = new BlockState[4096];
        final boolean[] solidOpaque = new boolean[4096];
        final boolean[] greedyHandled = new boolean[4096];
        final boolean[] leafLike = new boolean[4096];
        final int[] lightCache = new int[18 * 18 * 18];

        // 2D slice buffers for greedy rectangle merging (16x16 = 256 cells)
        final long[] sliceKey = new long[256];
        final float[] sliceU = new float[256];
        final float[] sliceV = new float[256];
        final int[] sliceColor = new int[256];
        final int[] sliceLight = new int[256];
        final boolean[] sliceVisited = new boolean[256];

        // 2D histogram scratch for 3D maximal inscribed solid box extraction
        final int[] runZ = new int[4096];
        final int[] heights = new int[16];

        // Per-section cached metadata carried from Phase 1 to Phase 2
        int geoMinX, geoMinY, geoMinZ, geoMaxX, geoMaxY, geoMaxZ;
        int[] occBox;
        int cutoutPromotedBlocks;
        boolean hasNonGreedyBlocks;
    }

    private GreedySectionMesher() {}

    public static boolean[] getCurrentHandledMask() {
        return SCRATCH.get().greedyHandled;
    }

    /**
     * Phase 1 (called at SectionCompiler.compile HEAD).
     * Returns true if at least one block in this section will be emitted by the greedy mesher.
     */
    public static boolean prepareSection(
            SectionPos sectionPos,
            RenderChunkRegion region,
            BlockRenderDispatcher blockRenderer
    ) {
        Scratchpad pad = SCRATCH.get();
        Arrays.fill(pad.greedyHandled, false);
        Arrays.fill(pad.solidOpaque, false);
        Arrays.fill(pad.leafLike, false);
        pad.occBox = null;
        pad.cutoutPromotedBlocks = 0;
        pad.hasNonGreedyBlocks = false;

        int originX = sectionPos.minBlockX();
        int originY = sectionPos.minBlockY();
        int originZ = sectionPos.minBlockZ();

        double chunkDistSq = computeChunkDistanceSq(sectionPos);
        boolean greedyEnabled = ClientConfig.ENABLE_GREEDY_MESHING.get();
        boolean lodGreedyActive = greedyEnabled
                && ClientConfig.ENABLE_DISTANCE_LOD_GREEDY.get()
                && chunkDistSq >= (double) ClientConfig.LOD_GREEDY_DISTANCE_CHUNKS.get()
                                * (double) ClientConfig.LOD_GREEDY_DISTANCE_CHUNKS.get();
        boolean cutoutPromoteEnabled = ClientConfig.ENABLE_CUTOUT_PROMOTION.get();
        boolean distantCutoutPromote = cutoutPromoteEnabled
                && chunkDistSq >= (double) ClientConfig.CUTOUT_PROMOTE_DISTANCE_CHUNKS.get()
                                * (double) ClientConfig.CUTOUT_PROMOTE_DISTANCE_CHUNKS.get();
        float uniformVarThreshold = ClientConfig.UNIFORM_SPRITE_VARIANCE_THRESHOLD.get().floatValue();
        float cutoutOpaqueThreshold = ClientConfig.CUTOUT_OPAQUE_RATIO_THRESHOLD.get().floatValue();

        BlockPos.MutableBlockPos mPos = new BlockPos.MutableBlockPos();

        int geoMinX = 16, geoMinY = 16, geoMinZ = 16;
        int geoMaxX = 0, geoMaxY = 0, geoMaxZ = 0;
        boolean hasAnyBlock = false;
        int solidCount = 0;

        // Pass 1: Flat-array section scan
        for (int y = 0; y < 16; y++) {
            int wy = originY + y;
            for (int z = 0; z < 16; z++) {
                int wz = originZ + z;
                for (int x = 0; x < 16; x++) {
                    int idx = (y << 8) | (z << 4) | x;
                    mPos.set(originX + x, wy, wz);
                    BlockState state = region.getBlockState(mPos);
                    pad.states[idx] = state;

                    if (state.isAir()) {
                        continue;
                    }

                    hasAnyBlock = true;
                    if (x < geoMinX) geoMinX = x;
                    if (y < geoMinY) geoMinY = y;
                    if (z < geoMinZ) geoMinZ = z;
                    if (x + 1 > geoMaxX) geoMaxX = x + 1;
                    if (y + 1 > geoMaxY) geoMaxY = y + 1;
                    if (z + 1 > geoMaxZ) geoMaxZ = z + 1;

                    if (state.getRenderShape() == RenderShape.MODEL) {
                        boolean fullOpaque = state.isSolidRender(region, mPos) && !state.hasBlockEntity();
                        if (fullOpaque) {
                            pad.solidOpaque[idx] = true;
                            solidCount++;
                        } else if (cutoutPromoteEnabled
                                && state.isCollisionShapeFullBlock(region, mPos)
                                && !state.hasBlockEntity()) {
                            pad.leafLike[idx] = true;
                        }
                    }
                }
            }
        }

        if (!hasAnyBlock) {
            SectionMetadataRegistry.put(sectionPos, SectionMetadata.EMPTY);
            return false;
        }

        pad.geoMinX = geoMinX;
        pad.geoMinY = geoMinY;
        pad.geoMinZ = geoMinZ;
        pad.geoMaxX = geoMaxX;
        pad.geoMaxY = geoMaxY;
        pad.geoMaxZ = geoMaxZ;
        pad.occBox = solidCount >= 64 ? extractLargestSolidBox(pad) : null;

        if (!greedyEnabled) {
            SectionMetadataRegistry.put(sectionPos, buildMetadata(
                    true, geoMinX, geoMinY, geoMinZ, geoMaxX, geoMaxY, geoMaxZ,
                    0b111111, pad.occBox
            ));
            return false;
        }

        // Pass 2: Classify greedy-eligible blocks
        RandomSource random = RandomSource.create(42L);
        boolean anyGreedyBlock = false;
        int cutoutPromoted = 0;

        for (int i = 0; i < 4096; i++) {
            BlockState state = pad.states[i];
            if (state.isAir()) continue;

            if (!pad.solidOpaque[i] && !pad.leafLike[i]) {
                pad.hasNonGreedyBlocks = true;
                continue;
            }

            BakedModel model = blockRenderer.getBlockModel(state);
            if (model.isCustomRenderer()) {
                pad.hasNonGreedyBlocks = true;
                continue;
            }

            random.setSeed(42L);
            ChunkRenderTypeSet renderTypes = model.getRenderTypes(state, random, ModelData.EMPTY);
            boolean isSolidLayer = renderTypes.contains(RenderType.solid());
            boolean isCutoutLayer = renderTypes.contains(RenderType.cutoutMipped())
                    || renderTypes.contains(RenderType.cutout());

            if (!isSolidLayer && !isCutoutLayer) {
                pad.hasNonGreedyBlocks = true;
                continue;
            }

            TextureAtlasSprite primarySprite = model.getParticleIcon(ModelData.EMPTY);
            if (primarySprite == null) {
                pad.hasNonGreedyBlocks = true;
                continue;
            }
            SpriteMetrics metrics = SpriteAnalysisCache.getOrAnalyze(primarySprite);
            if (metrics.animated()) {
                pad.hasNonGreedyBlocks = true;
                continue;
            }

            if (pad.solidOpaque[i] && isSolidLayer) {
                if (metrics.rgbStdDev() <= uniformVarThreshold || lodGreedyActive) {
                    pad.greedyHandled[i] = true;
                    anyGreedyBlock = true;
                } else {
                    pad.hasNonGreedyBlocks = true;
                }
            } else if (pad.leafLike[i] && isCutoutLayer && cutoutPromoteEnabled) {
                if (metrics.opaqueRatio() >= cutoutOpaqueThreshold) {
                    int x = i & 15;
                    int z = (i >>> 4) & 15;
                    int y = (i >>> 8) & 15;
                    if (distantCutoutPromote || countOpaqueOrLeafNeighbors(pad, x, y, z) >= 3) {
                        pad.greedyHandled[i] = true;
                        pad.solidOpaque[i] = true;
                        anyGreedyBlock = true;
                        cutoutPromoted++;
                    } else {
                        pad.hasNonGreedyBlocks = true;
                    }
                } else {
                    pad.hasNonGreedyBlocks = true;
                }
            } else {
                pad.hasNonGreedyBlocks = true;
            }
        }

        pad.cutoutPromotedBlocks = cutoutPromoted;

        if (!anyGreedyBlock) {
            SectionMetadataRegistry.put(sectionPos, buildMetadata(
                    true, geoMinX, geoMinY, geoMinZ, geoMaxX, geoMaxY, geoMaxZ,
                    0b111111, pad.occBox
            ));
            return false;
        }

        // Pass 3: Pre-cache 18x18x18 packed lightmap in flat array
        for (int ly = -1; ly <= 16; ly++) {
            int wy = originY + ly;
            int yOff = (ly + 1) * 324;
            for (int lz = -1; lz <= 16; lz++) {
                int wz = originZ + lz;
                int zOff = yOff + (lz + 1) * 18;
                for (int lx = -1; lx <= 16; lx++) {
                    mPos.set(originX + lx, wy, wz);
                    pad.lightCache[zOff + (lx + 1)] = LevelRenderer.getLightColor(region, mPos);
                }
            }
        }

        return true;
    }

    /**
     * Phase 2 (called right before SectionCompiler finalizes bufferLayers).
     * Runs exact 2D Greedy Rectangle Merging across all 6 cardinal directions and writes
     * merged super-quads directly into RenderType.solid().
     */
    public static void emitPreparedGreedyMesh(
            SectionPos sectionPos,
            RenderChunkRegion region,
            BlockRenderDispatcher blockRenderer,
            Function<RenderType, BufferBuilder> layerSupplier
    ) {
        Scratchpad pad = SCRATCH.get();
        int originX = sectionPos.minBlockX();
        int originY = sectionPos.minBlockY();
        int originZ = sectionPos.minBlockZ();

        BlockPos.MutableBlockPos mPos = new BlockPos.MutableBlockPos();
        BlockColors blockColors = Minecraft.getInstance().getBlockColors();
        RandomSource random = RandomSource.create(42L);

        BufferBuilder solidBuffer = null;
        int rawFaces = 0;
        int mergedQuads = 0;
        int emittedDirMask = 0;

        for (Direction dir : DIRECTIONS) {
            int dirOrd = dir.ordinal();
            float shade = DIRECTION_SHADE[dirOrd];
            int nx = dir.getStepX();
            int ny = dir.getStepY();
            int nz = dir.getStepZ();

            for (int slice = 0; slice < 16; slice++) {
                Arrays.fill(pad.sliceKey, 0L);
                Arrays.fill(pad.sliceVisited, false);
                boolean sliceHasFace = false;

                for (int v = 0; v < 16; v++) {
                    for (int u = 0; u < 16; u++) {
                        int x, y, z;
                        switch (dir.getAxis()) {
                            case Y -> { x = u; y = slice; z = v; }
                            case Z -> { x = u; y = v; z = slice; }
                            default -> { x = slice; y = v; z = u; }
                        }

                        int idx = (y << 8) | (z << 4) | x;
                        if (!pad.greedyHandled[idx]) continue;

                        int adjX = x + nx;
                        int adjY = y + ny;
                        int adjZ = z + nz;
                        if (adjX >= 0 && adjX < 16 && adjY >= 0 && adjY < 16 && adjZ >= 0 && adjZ < 16) {
                            if (pad.solidOpaque[(adjY << 8) | (adjZ << 4) | adjX]) {
                                continue;
                            }
                        } else {
                            mPos.set(originX + adjX, originY + adjY, originZ + adjZ);
                            if (region.getBlockState(mPos).isSolidRender(region, mPos)) {
                                continue;
                            }
                        }

                        BlockState state = pad.states[idx];
                        BakedModel model = blockRenderer.getBlockModel(state);
                        random.setSeed(42L);
                        List<BakedQuad> quads = model.getQuads(state, dir, random, ModelData.EMPTY, RenderType.solid());
                        if (quads.isEmpty()) {
                            quads = model.getQuads(state, dir, random, ModelData.EMPTY, RenderType.cutoutMipped());
                        }

                        TextureAtlasSprite sprite;
                        int tintIndex = -1;
                        if (!quads.isEmpty()) {
                            BakedQuad q = quads.get(0);
                            sprite = q.getSprite();
                            tintIndex = q.getTintIndex();
                        } else {
                            sprite = model.getParticleIcon(ModelData.EMPTY);
                        }
                        if (sprite == null) continue;

                        SpriteMetrics metrics = SpriteAnalysisCache.getOrAnalyze(sprite);

                        int tintR = 255, tintG = 255, tintB = 255;
                        if (tintIndex >= 0) {
                            mPos.set(originX + x, originY + y, originZ + z);
                            int biomeRgb = blockColors.getColor(state, region, mPos, tintIndex);
                            if (biomeRgb != -1) {
                                tintR = (biomeRgb >>> 16) & 0xFF;
                                tintG = (biomeRgb >>> 8) & 0xFF;
                                tintB = biomeRgb & 0xFF;
                            }
                        }

                        int r = clampByte((int) (tintR * shade));
                        int g = clampByte((int) (tintG * shade));
                        int b = clampByte((int) (tintB * shade));
                        int packedColor = (r << 16) | (g << 8) | b;

                        int packedLight = pad.lightCache[((adjY + 1) * 324) + ((adjZ + 1) * 18) + (adjX + 1)];

                        int spriteId = sprite.contents().name().hashCode() & 0xFFFFFF;
                        int lightKey = ((packedLight >>> 4) & 0xF) | (((packedLight >>> 20) & 0xF) << 4);
                        long mergeKey = 1L
                                | ((long) spriteId << 1)
                                | ((long) (packedColor & 0xFFFFFF) << 25)
                                | ((long) (lightKey & 0xFF) << 49);

                        int cell = (v << 4) | u;
                        pad.sliceKey[cell] = mergeKey;
                        pad.sliceU[cell] = metrics.uCenter();
                        pad.sliceV[cell] = metrics.vCenter();
                        pad.sliceColor[cell] = packedColor;
                        pad.sliceLight[cell] = packedLight;
                        sliceHasFace = true;
                        rawFaces++;
                    }
                }

                if (!sliceHasFace) continue;
                emittedDirMask |= (1 << dirOrd);

                if (solidBuffer == null) {
                    solidBuffer = layerSupplier.apply(RenderType.solid());
                }

                // 2D Greedy Rectangle Packing
                for (int v = 0; v < 16; v++) {
                    for (int u = 0; u < 16; u++) {
                        int startCell = (v << 4) | u;
                        long key = pad.sliceKey[startCell];
                        if (key == 0L || pad.sliceVisited[startCell]) continue;

                        int w = 1;
                        while (u + w < 16) {
                            int next = (v << 4) | (u + w);
                            if (pad.sliceVisited[next] || pad.sliceKey[next] != key) break;
                            w++;
                        }

                        int h = 1;
                        outer:
                        while (v + h < 16) {
                            int rowBase = (v + h) << 4;
                            for (int du = 0; du < w; du++) {
                                int check = rowBase | (u + du);
                                if (pad.sliceVisited[check] || pad.sliceKey[check] != key) {
                                    break outer;
                                }
                            }
                            h++;
                        }

                        for (int dv = 0; dv < h; dv++) {
                            int rowBase = (v + dv) << 4;
                            for (int du = 0; du < w; du++) {
                                pad.sliceVisited[rowBase | (u + du)] = true;
                            }
                        }

                        emitGreedyQuad(
                                solidBuffer, dir, slice, u, v, w, h,
                                pad.sliceU[startCell], pad.sliceV[startCell],
                                pad.sliceColor[startCell], pad.sliceLight[startCell]
                        );
                        mergedQuads++;
                    }
                }
            }
        }

        OffloadTelemetry.recordSectionMesh(rawFaces, mergedQuads, pad.cutoutPromotedBlocks);

        int finalDirMask = pad.hasNonGreedyBlocks ? 0b111111 : emittedDirMask;
        SectionMetadataRegistry.put(sectionPos, buildMetadata(
                true,
                pad.geoMinX, pad.geoMinY, pad.geoMinZ,
                pad.geoMaxX, pad.geoMaxY, pad.geoMaxZ,
                finalDirMask, pad.occBox
        ));
    }

    private static void emitGreedyQuad(
            VertexConsumer consumer,
            Direction dir,
            int slice, int u, int v, int w, int h,
            float uTex, float vTex,
            int packedRgb, int packedLight
    ) {
        int r = (packedRgb >>> 16) & 0xFF;
        int g = (packedRgb >>> 8) & 0xFF;
        int b = packedRgb & 0xFF;

        float nx = dir.getStepX();
        float ny = dir.getStepY();
        float nz = dir.getStepZ();

        switch (dir) {
            case UP -> {
                float y = slice + 1.0f;
                float x0 = u, x1 = u + w;
                float z0 = v, z1 = v + h;
                putVertex(consumer, x0, y, z0, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x0, y, z1, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x1, y, z1, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x1, y, z0, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
            }
            case DOWN -> {
                float y = slice;
                float x0 = u, x1 = u + w;
                float z0 = v, z1 = v + h;
                putVertex(consumer, x0, y, z1, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x0, y, z0, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x1, y, z0, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x1, y, z1, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
            }
            case NORTH -> {
                float z = slice;
                float x0 = u, x1 = u + w;
                float y0 = v, y1 = v + h;
                putVertex(consumer, x1, y1, z, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x1, y0, z, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x0, y0, z, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x0, y1, z, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
            }
            case SOUTH -> {
                float z = slice + 1.0f;
                float x0 = u, x1 = u + w;
                float y0 = v, y1 = v + h;
                putVertex(consumer, x0, y1, z, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x0, y0, z, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x1, y0, z, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x1, y1, z, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
            }
            case WEST -> {
                float x = slice;
                float z0 = u, z1 = u + w;
                float y0 = v, y1 = v + h;
                putVertex(consumer, x, y1, z0, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x, y0, z0, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x, y0, z1, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x, y1, z1, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
            }
            case EAST -> {
                float x = slice + 1.0f;
                float z0 = u, z1 = u + w;
                float y0 = v, y1 = v + h;
                putVertex(consumer, x, y1, z1, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x, y0, z1, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x, y0, z0, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
                putVertex(consumer, x, y1, z0, r, g, b, uTex, vTex, packedLight, nx, ny, nz);
            }
        }
    }

    private static void putVertex(
            VertexConsumer c,
            float x, float y, float z,
            int r, int g, int b,
            float u, float v,
            int packedLight,
            float nx, float ny, float nz
    ) {
        c.addVertex(x, y, z)
         .setColor(r, g, b, 255)
         .setUv(u, v)
         .setLight(packedLight)
         .setNormal(nx, ny, nz);
    }

    private static int countOpaqueOrLeafNeighbors(Scratchpad pad, int x, int y, int z) {
        int count = 0;
        if (x > 0 && (pad.solidOpaque[(y << 8) | (z << 4) | (x - 1)] || pad.leafLike[(y << 8) | (z << 4) | (x - 1)])) count++;
        if (x < 15 && (pad.solidOpaque[(y << 8) | (z << 4) | (x + 1)] || pad.leafLike[(y << 8) | (z << 4) | (x + 1)])) count++;
        if (y > 0 && (pad.solidOpaque[((y - 1) << 8) | (z << 4) | x] || pad.leafLike[((y - 1) << 8) | (z << 4) | x])) count++;
        if (y < 15 && (pad.solidOpaque[((y + 1) << 8) | (z << 4) | x] || pad.leafLike[((y + 1) << 8) | (z << 4) | x])) count++;
        if (z > 0 && (pad.solidOpaque[(y << 8) | ((z - 1) << 4) | x] || pad.leafLike[(y << 8) | ((z - 1) << 4) | x])) count++;
        if (z < 15 && (pad.solidOpaque[(y << 8) | ((z + 1) << 4) | x] || pad.leafLike[(y << 8) | ((z + 1) << 4) | x])) count++;
        return count;
    }

    private static int[] extractLargestSolidBox(Scratchpad pad) {
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                int run = 0;
                for (int z = 15; z >= 0; z--) {
                    int idx = (y << 8) | (z << 4) | x;
                    run = pad.solidOpaque[idx] ? (run + 1) : 0;
                    pad.runZ[idx] = run;
                }
            }
        }

        int bestVol = 63;
        int bMinX = 0, bMinY = 0, bMinZ = 0, bMaxX = 0, bMaxY = 0, bMaxZ = 0;

        for (int z0 = 0; z0 < 16; z0 += 2) {
            for (int y0 = 0; y0 < 16; y0 += 2) {
                Arrays.fill(pad.heights, 16);
                for (int y1 = y0; y1 < 16; y1++) {
                    int dy = y1 - y0 + 1;
                    for (int x = 0; x < 16; x++) {
                        int rz = pad.runZ[(y1 << 8) | (z0 << 4) | x];
                        if (rz < pad.heights[x]) {
                            pad.heights[x] = rz;
                        }
                    }

                    for (int x0 = 0; x0 < 16; x0++) {
                        int minD = pad.heights[x0];
                        if (minD < 2) continue;
                        for (int x1 = x0; x1 < 16; x1++) {
                            int d = pad.heights[x1];
                            if (d < minD) minD = d;
                            if (minD < 2) break;
                            int vol = (x1 - x0 + 1) * dy * minD;
                            if (vol > bestVol) {
                                bestVol = vol;
                                bMinX = x0;
                                bMinY = y0;
                                bMinZ = z0;
                                bMaxX = x1 + 1;
                                bMaxY = y1 + 1;
                                bMaxZ = z0 + minD;
                            }
                        }
                    }
                }
            }
        }

        if (bestVol < 64) return null;
        return new int[]{bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ};
    }

    private static SectionMetadata buildMetadata(
            boolean hasGeo,
            int minX, int minY, int minZ,
            int maxX, int maxY, int maxZ,
            int dirMask,
            int[] occBox
    ) {
        if (occBox != null) {
            return new SectionMetadata(
                    hasGeo, minX, minY, minZ, maxX, maxY, maxZ,
                    dirMask,
                    true, occBox[0], occBox[1], occBox[2], occBox[3], occBox[4], occBox[5]
            );
        }
        return new SectionMetadata(
                hasGeo, minX, minY, minZ, maxX, maxY, maxZ,
                dirMask,
                false, 0, 0, 0, 0, 0, 0
        );
    }

    private static double computeChunkDistanceSq(SectionPos pos) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return 0.0;
        double dx = (pos.x() + 0.5) - (mc.player.getX() / 16.0);
        double dz = (pos.z() + 0.5) - (mc.player.getZ() / 16.0);
        return dx * dx + dz * dz;
    }

    private static int clampByte(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }
}
