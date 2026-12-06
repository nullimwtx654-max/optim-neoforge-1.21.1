package com.optim.cull;

/**
 * Compact per-16x16x16 chunk section metadata computed on CPU worker threads
 * during chunk compilation and consumed by the CPU Hi-Z rasterizer,
 * Directional Face-Cone culler, and Sub-Pixel footprint culler.
 *
 * All coordinates are section-local in [0..16].
 */
public final class SectionMetadata {
    public static final SectionMetadata EMPTY = new SectionMetadata(
            false, 16, 16, 16, 0, 0, 0,
            0,
            false, 0, 0, 0, 0, 0, 0
    );

    // Tight geometry bounding box (replaces loose 16x16x16 box for tighter culling)
    public final boolean hasGeometry;
    public final byte minX, minY, minZ;
    public final byte maxX, maxY, maxZ;

    // 6-bit mask of emitted Direction ordinals (bit d = 1 if at least one face points in Direction.values()[d])
    public final int directionMask;

    // Largest inscribed fully-opaque solid box inside this section (for conservative CPU Hi-Z rasterization)
    public final boolean hasOccluderBox;
    public final byte occMinX, occMinY, occMinZ;
    public final byte occMaxX, occMaxY, occMaxZ;
    public final int occluderVolume;

    public SectionMetadata(
            boolean hasGeometry,
            int minX, int minY, int minZ,
            int maxX, int maxY, int maxZ,
            int directionMask,
            boolean hasOccluderBox,
            int occMinX, int occMinY, int occMinZ,
            int occMaxX, int occMaxY, int occMaxZ
    ) {
        this.hasGeometry = hasGeometry;
        this.minX = (byte) minX;
        this.minY = (byte) minY;
        this.minZ = (byte) minZ;
        this.maxX = (byte) maxX;
        this.maxY = (byte) maxY;
        this.maxZ = (byte) maxZ;
        this.directionMask = directionMask;
        this.hasOccluderBox = hasOccluderBox;
        this.occMinX = (byte) occMinX;
        this.occMinY = (byte) occMinY;
        this.occMinZ = (byte) occMinZ;
        this.occMaxX = (byte) occMaxX;
        this.occMaxY = (byte) occMaxY;
        this.occMaxZ = (byte) occMaxZ;
        this.occluderVolume = hasOccluderBox
                ? (occMaxX - occMinX) * (occMaxY - occMinY) * (occMaxZ - occMinZ)
                : 0;
    }
}
