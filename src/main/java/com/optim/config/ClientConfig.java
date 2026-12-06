package com.optim.config;

import net.neoforged.neoforge.common.ModConfigSpec;

public final class ClientConfig {
    public static final ModConfigSpec SPEC;

    // 1. Atlas-Safe 2D Greedy Meshing
    public static final ModConfigSpec.BooleanValue ENABLE_GREEDY_MESHING;
    public static final ModConfigSpec.DoubleValue UNIFORM_SPRITE_VARIANCE_THRESHOLD;
    public static final ModConfigSpec.BooleanValue ENABLE_DISTANCE_LOD_GREEDY;
    public static final ModConfigSpec.IntValue LOD_GREEDY_DISTANCE_CHUNKS;

    // 2. CPU Software Hi-Z Occlusion Culling
    public static final ModConfigSpec.BooleanValue ENABLE_CPU_HIZ_CULLING;
    public static final ModConfigSpec.IntValue HIZ_WIDTH;
    public static final ModConfigSpec.IntValue HIZ_HEIGHT;
    public static final ModConfigSpec.IntValue HIZ_MAX_OCCLUDERS;
    public static final ModConfigSpec.DoubleValue HIZ_DEPTH_BIAS;

    // 3. CPU O(N) Front-to-Back Early-Z Sorting
    public static final ModConfigSpec.BooleanValue ENABLE_FRONT_TO_BACK_SORT;

    // 4. CPU Cutout-to-Opaque Promotion (Kills GPU discard/alpha-test stalls)
    public static final ModConfigSpec.BooleanValue ENABLE_CUTOUT_PROMOTION;
    public static final ModConfigSpec.DoubleValue CUTOUT_OPAQUE_RATIO_THRESHOLD;
    public static final ModConfigSpec.IntValue CUTOUT_PROMOTE_DISTANCE_CHUNKS;

    // 5. CPU Directional Face-Cone & Sub-Pixel Culling
    public static final ModConfigSpec.BooleanValue ENABLE_FACE_CONE_CULLING;
    public static final ModConfigSpec.BooleanValue ENABLE_SUBPIXEL_CULLING;
    public static final ModConfigSpec.DoubleValue SUBPIXEL_MIN_AREA_PX;

    // 6. Telemetry
    public static final ModConfigSpec.BooleanValue SHOW_F3_TELEMETRY;

    static {
        ModConfigSpec.Builder b = new ModConfigSpec.Builder();

        b.comment("1. Atlas-Safe 2D Greedy Meshing (merges coplanar faces on CPU worker threads to slash GPU vertex count)")
         .push("greedy_meshing");
        ENABLE_GREEDY_MESHING = b
                .comment("Enable CPU 2D bitmask greedy meshing during chunk compilation.")
                .define("enabled", true);
        UNIFORM_SPRITE_VARIANCE_THRESHOLD = b
                .comment("Max RGB standard deviation (0..255) for a block texture to be greedy-merged at ALL distances with zero visual loss (e.g. concrete, snow, terracotta, ice, smooth stone).")
                .defineInRange("uniformSpriteVarianceThreshold", 14.0, 0.0, 64.0);
        ENABLE_DISTANCE_LOD_GREEDY = b
                .comment("Beyond lodGreedyDistanceChunks, collapse noisy full-cube textures into CPU-averaged color + center-texel UV greedy super-quads (eliminates GPU texture-cache thrashing and cuts distant vertex count by 70-90%).")
                .define("enableDistanceLodGreedy", true);
        LOD_GREEDY_DISTANCE_CHUNKS = b
                .comment("Chunk distance from player where full-cube noisy blocks switch to CPU-averaged atlas-safe greedy super-quads.")
                .defineInRange("lodGreedyDistanceChunks", 4, 1, 32);
        b.pop();

        b.comment("2. CPU Software Hierarchical Z-Buffer (rasterizes solid chunk occluders on CPU to skip hidden GPU draw calls)")
         .push("cpu_hiz_culling");
        ENABLE_CPU_HIZ_CULLING = b
                .comment("Enable CPU software Hi-Z occlusion culling before submitting chunk VBOs to the GPU.")
                .define("enabled", true);
        HIZ_WIDTH = b
                .comment("Base width of the CPU software Z-buffer pyramid (power-of-two multiples recommended, e.g. 128 or 160).")
                .defineInRange("width", 128, 64, 256);
        HIZ_HEIGHT = b
                .comment("Base height of the CPU software Z-buffer pyramid (e.g. 72 or 90).")
                .defineInRange("height", 72, 36, 144);
        HIZ_MAX_OCCLUDERS = b
                .comment("Maximum number of nearest solid chunk occluder boxes rasterized into the CPU Hi-Z buffer per frame.")
                .defineInRange("maxOccluders", 96, 16, 256);
        HIZ_DEPTH_BIAS = b
                .comment("Conservative NDC depth bias to guarantee zero false-positive occlusion pop-in.")
                .defineInRange("depthBias", 0.0015, 0.0, 0.05);
        b.pop();

        b.comment("3. CPU O(N) Front-to-Back Distance Bucket Sorting (maximizes GPU Hardware Early-Z / Forward Pixel Kill)")
         .push("front_to_back_sort");
        ENABLE_FRONT_TO_BACK_SORT = b
                .comment("Sort visible chunk sections front-to-back on the CPU via 64-bucket counting sort before opaque drawing.")
                .define("enabled", true);
        b.pop();

        b.comment("4. CPU Cutout-to-Opaque Promotion (eliminates GPU fragment 'discard' stalls on tile-based GPUs)")
         .push("cutout_promotion");
        ENABLE_CUTOUT_PROMOTION = b
                .comment("Promote interior/distant high-opacity cutout blocks (leaves, dense foliage) from cutoutMipped to solid on the CPU so the GPU keeps Hardware Early-Z enabled.")
                .define("enabled", true);
        CUTOUT_OPAQUE_RATIO_THRESHOLD = b
                .comment("Minimum fraction of opaque pixels (0.0..1.0) a cutout sprite must have to qualify for opaque promotion.")
                .defineInRange("opaqueRatioThreshold", 0.55, 0.25, 0.99);
        CUTOUT_PROMOTE_DISTANCE_CHUNKS = b
                .comment("Chunk distance beyond which qualifying cutout faces are promoted to solid (interior surrounded leaves are always promoted).")
                .defineInRange("promoteDistanceChunks", 3, 1, 32);
        b.pop();

        b.comment("5. CPU Directional Face-Cone & Sub-Pixel Culling")
         .push("micro_culling");
        ENABLE_FACE_CONE_CULLING = b
                .comment("Skip entire chunk sections on the CPU when all emitted face normals point away from the camera relative to the section's tight AABB.")
                .define("enableFaceConeCulling", true);
        ENABLE_SUBPIXEL_CULLING = b
                .comment("Skip distant chunk sections whose tight geometry AABB projects to fewer than subpixelMinAreaPx screen pixels.")
                .define("enableSubpixelCulling", true);
        SUBPIXEL_MIN_AREA_PX = b
                .comment("Minimum projected screen area in square pixels required to submit a chunk section to the GPU.")
                .defineInRange("subpixelMinAreaPx", 2.0, 0.25, 16.0);
        b.pop();

        b.comment("6. Debug & Telemetry")
         .push("debug");
        SHOW_F3_TELEMETRY = b
                .comment("Show live CPU-to-GPU offload counters on the F3 debug screen.")
                .define("showF3Telemetry", true);
        b.pop();

        SPEC = b.build();
    }

    private ClientConfig() {}
}
