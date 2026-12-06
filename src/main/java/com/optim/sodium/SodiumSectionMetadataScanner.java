package com.optim.sodium;

import com.optim.cull.SectionMetadata;
import com.optim.cull.SectionMetadataRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.Arrays;

/**
 * Lightweight, frame-budgeted CPU scanner used in Sodium mode (when Sodium replaces vanilla SectionCompiler).
 * Extracts Tight Geometry AABBs and Largest Inscribed Solid Occluder Boxes directly from ClientLevel
 * LevelChunkSections so Optim's CPU Software Hi-Z Occlusion Culler & Sub-Pixel Culler can cull hidden
 * Sodium RenderSections before Sodium submits them to OpenLTW/Mali!
 */
public final class SodiumSectionMetadataScanner {
    private static final int MAX_SCANS_PER_FRAME = 10;

    private static int scansThisFrame = 0;

    private static final boolean[] SOLID_SCRATCH = new boolean[4096];
    private static final int[] RUN_Z_SCRATCH = new int[4096];
    private static final int[] HEIGHTS_SCRATCH = new int[16];
    private static final BlockPos.MutableBlockPos MPOS = new BlockPos.MutableBlockPos();

    private SodiumSectionMetadataScanner() {}

    public static void beginFrame() {
        scansThisFrame = 0;
    }

    /**
     * Returns cached SectionMetadata for (cx, cy, cz), or scans up to MAX_SCANS_PER_FRAME
     * new sections per frame so frame pacing stays rock-solid.
     */
    public static SectionMetadata getOrScan(int cx, int cy, int cz) {
        long secLong = SectionPos.asLong(cx, cy, cz);
        SectionMetadata cached = SectionMetadataRegistry.get(secLong);
        if (cached != null) {
            return cached;
        }
        if (scansThisFrame >= MAX_SCANS_PER_FRAME) {
            return null;
        }

        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) return null;

        int sectionIndex = level.getSectionIndexFromSectionY(cy);
        if (sectionIndex < 0 || sectionIndex >= level.getSectionsCount()) {
            return null;
        }

        LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
        if (chunk == null) return null;

        LevelChunkSection section = chunk.getSection(sectionIndex);
        scansThisFrame++;

        if (section == null || section.hasOnlyAir()) {
            SectionMetadataRegistry.put(SectionPos.of(cx, cy, cz), SectionMetadata.EMPTY);
            return SectionMetadata.EMPTY;
        }

        Arrays.fill(SOLID_SCRATCH, false);
        int originX = cx << 4;
        int originY = cy << 4;
        int originZ = cz << 4;

        int minX = 16, minY = 16, minZ = 16;
        int maxX = 0, maxY = 0, maxZ = 0;
        boolean hasAny = false;
        int solidCount = 0;

        for (int y = 0; y < 16; y++) {
            int wy = originY + y;
            for (int z = 0; z < 16; z++) {
                int wz = originZ + z;
                for (int x = 0; x < 16; x++) {
                    BlockState state = section.getBlockState(x, y, z);
                    if (state.isAir()) continue;

                    hasAny = true;
                    if (x < minX) minX = x;
                    if (y < minY) minY = y;
                    if (z < minZ) minZ = z;
                    if (x + 1 > maxX) maxX = x + 1;
                    if (y + 1 > maxY) maxY = y + 1;
                    if (z + 1 > maxZ) maxZ = z + 1;

                    if (state.getRenderShape() == RenderShape.MODEL && !state.hasBlockEntity()) {
                        MPOS.set(originX + x, wy, wz);
                        if (state.isSolidRender(level, MPOS)) {
                            SOLID_SCRATCH[(y << 8) | (z << 4) | x] = true;
                            solidCount++;
                        }
                    }
                }
            }
        }

        if (!hasAny) {
            SectionMetadataRegistry.put(SectionPos.of(cx, cy, cz), SectionMetadata.EMPTY);
            return SectionMetadata.EMPTY;
        }

        int[] occBox = solidCount >= 64 ? extractLargestSolidBox() : null;
        SectionMetadata meta;
        if (occBox != null) {
            meta = new SectionMetadata(
                    true, minX, minY, minZ, maxX, maxY, maxZ,
                    0b111111,
                    true, occBox[0], occBox[1], occBox[2], occBox[3], occBox[4], occBox[5]
            );
        } else {
            meta = new SectionMetadata(
                    true, minX, minY, minZ, maxX, maxY, maxZ,
                    0b111111,
                    false, 0, 0, 0, 0, 0, 0
            );
        }

        SectionMetadataRegistry.put(SectionPos.of(cx, cy, cz), meta);
        return meta;
    }

    private static int[] extractLargestSolidBox() {
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                int run = 0;
                for (int z = 15; z >= 0; z--) {
                    int idx = (y << 8) | (z << 4) | x;
                    run = SOLID_SCRATCH[idx] ? (run + 1) : 0;
                    RUN_Z_SCRATCH[idx] = run;
                }
            }
        }

        int bestVol = 63;
        int bMinX = 0, bMinY = 0, bMinZ = 0, bMaxX = 0, bMaxY = 0, bMaxZ = 0;

        for (int z0 = 0; z0 < 16; z0 += 2) {
            for (int y0 = 0; y0 < 16; y0 += 2) {
                Arrays.fill(HEIGHTS_SCRATCH, 16);
                for (int y1 = y0; y1 < 16; y1++) {
                    int dy = y1 - y0 + 1;
                    for (int x = 0; x < 16; x++) {
                        int rz = RUN_Z_SCRATCH[(y1 << 8) | (z0 << 4) | x];
                        if (rz < HEIGHTS_SCRATCH[x]) {
                            HEIGHTS_SCRATCH[x] = rz;
                        }
                    }
                    for (int x0 = 0; x0 < 16; x0++) {
                        int minD = HEIGHTS_SCRATCH[x0];
                        if (minD < 2) continue;
                        for (int x1 = x0; x1 < 16; x1++) {
                            int d = HEIGHTS_SCRATCH[x1];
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
}
