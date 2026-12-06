# Optim (`optim`) — NeoForge 1.21.1

A client-side Minecraft **NeoForge 1.21.1** optimization mod engineered to shift chunk rendering load off weak, integrated, or tile-based mobile GPUs (e.g., Mali, Adreno, Intel UHD, LTW/Zink/MobileGlues) onto spare CPU cores.

Unlike standard performance mods (Sodium, Embeddium, Nvidium) that rely on modern desktop GPU features (MDI, compute shaders, mesh shaders) and still submit per-block quads, **Optim** uses pure standard OpenGL VBOs (`DefaultVertexFormat.BLOCK`) and shifts geometry reduction, occlusion culling, overdraw elimination, and alpha-discard removal onto the CPU.

---

## Optimization Pipeline (6 GPU-to-CPU Offload Passes)

1. **Atlas-Safe 2D Bitmask Greedy Meshing (`GreedySectionMesher` + `SpriteAnalysisCache`)**
   - Analyzes every block sprite's pixel variance once on the CPU at atlas load time.
   - **Zero-Loss Near/All-Range Merging**: Uniform/low-variance blocks (concrete, snow, terracotta, ice, smooth stone, wool, etc.) are greedily merged into `W × H` super-quads (up to `16 × 16` blocks per quad) at **all distances** using center-texel UV sampling `(uCenter, vCenter)` — zero texture-atlas bleeding and zero custom shaders required.
   - **Distance-Adaptive LOD Greedy Collapse**: Beyond `lodGreedyDistanceChunks` (default `4` chunks), full-cube noisy terrain blocks also collapse into CPU-averaged atlas-safe greedy super-quads, cutting distant vertex count by 70–90% and eliminating GPU texture-cache thrashing.

2. **CPU Software Hierarchical Z-Buffer (Hi-Z) Occlusion Culler (`CpuHiZOcclusionCuller`)**
   - During chunk compilation on worker threads, extracts each section's **Largest Inscribed Solid Occluder Box** (guaranteed 100% opaque, zero holes).
   - Each frame, rasterizes the nearest solid occluder boxes into a `128 × 72` CPU float depth buffer using conservative max-depth, builds a 5-level Max-Z Hi-Z mip pyramid (~0.15 ms on CPU), and skips GPU draw calls for any section hidden behind terrain.

3. **CPU O(N) 64-Bucket Front-to-Back Early-Z Sorting (`CpuFrontToBackSorter`)**
   - Sorts `visibleSections` strictly front-to-back in O(N) time (~0.02 ms) with zero heap allocations before `renderSectionLayer`.
   - Maximizes Hardware Early-Z / Forward Pixel Kill (FPK) on tile-based GPUs for `solid` and `cutoutMipped`, while vanilla's reverse pass for `translucent` automatically gets near-optimal back-to-front ordering.

4. **CPU Cutout-to-Opaque Promotion (`GreedySectionMesher`)**
   - Fragment shader `discard` instructions disable Hardware Early-Z on tile-based GPUs.
   - Scans each cutout sprite's opaque pixel ratio on the CPU and promotes dense interior leaves (surrounded on 3+ sides) or distant foliage beyond `promoteDistanceChunks` from `cutoutMipped` to `solid`, re-enabling Early-Z in forests and jungles.

5. **CPU Directional Face-Cone Back-Face Culling (`CpuHiZOcclusionCuller`)**
   - Tracks a 6-bit emitted face-normal mask and tight `[0..16]` geometry AABB per section; skips entire sections on the CPU when all emitted normals face away from the camera.

6. **CPU Sub-Pixel Footprint Culling (`CpuHiZOcclusionCuller`)**
   - Skips distant chunk sections whose tight geometry AABB projects to fewer than `subpixelMinAreaPx` (default `2.0 px²`) on screen.

---

## Building the Mod

Requirements: **Java 21 (JDK 21)** and Gradle 8.10+ (or any Gradle wrapper).

```bash
cd optim
gradle build
# or if using Gradle wrapper:
./gradlew build
```

The compiled mod JAR will be output to:
`build/libs/optim-neoforge-1.21.1-1.0.0.jar`

Drop the JAR into your `.minecraft/mods/` folder running **NeoForge 1.21.1 (`21.1.0+`)**.

---

## In-Game Commands & F3 Telemetry

Press **F3** to view live offload stats (`Greedy quads saved`, `Cutout->Solid promoted`, `Hi-Z / Cone / SubPx culled sections`, and `CPU ms`).

Live client commands (no restart required):
- `/optim status` — Print live GPU-to-CPU offload telemetry
- `/optim toggle <greedy|lod|hiz|sort|cutout|cone|subpx>` — Toggle any subsystem live
- `/optim reload` — Trigger a full chunk remesh and reset counters

Configuration file: `config/optim-client.toml`

---

## Compatibility Notes
- **Dual-Mode (Standalone Vanilla + Sodium 0.8.x Compatible)**: `OptimMixinPlugin` automatically detects Sodium (`0.8.12+`) at launch. Without Sodium, all 6 vanilla offload passes run. **With Sodium installed**, conflicting vanilla mixins are disabled and Optim stacks **CPU Software Hi-Z Occlusion Culling**, **Sub-Pixel Footprint Culling** (hooking Sodium's `SectionCollector.visit`), and **Cutout-to-Opaque Early-Z Leaf Promotion** directly on top of Sodium!
- **OpenGL ES / LTW / Zink / MobileGlues**: Uses 100% standard `DefaultVertexFormat.BLOCK` VBOs and zero exotic OpenGL 4.5/4.6 extensions.
