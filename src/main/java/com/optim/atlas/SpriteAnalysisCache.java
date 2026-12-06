package com.optim.atlas;

import com.optim.mixin.SpriteContentsAccessor;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.ResourceLocation;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Analyzes block TextureAtlasSprites once on the CPU (cached until atlas reload)
 * to extract:
 *  - Average RGB color (for distance-LOD atlas-safe greedy super-quads)
 *  - RGB standard deviation (to detect uniform/near-uniform textures safe for
 *    lossless greedy merging at ALL distances without custom shaders)
 *  - Opaque pixel ratio (for CPU cutout-to-opaque promotion of leaves/foliage)
 *  - Animation flag (prevents collapsing animated sprites like water/lava/fire)
 */
public final class SpriteAnalysisCache {
    private static final ConcurrentHashMap<ResourceLocation, SpriteMetrics> CACHE = new ConcurrentHashMap<>();

    public record SpriteMetrics(
            int meanR,
            int meanG,
            int meanB,
            float rgbStdDev,
            float opaqueRatio,
            boolean animated,
            float uCenter,
            float vCenter
    ) {
        /** Packed 0xFFBBGGRR-style RGB components for fast vertex tint multiplication */
        public int meanRgbPacked() {
            return ((meanR & 0xFF) << 16) | ((meanG & 0xFF) << 8) | (meanB & 0xFF);
        }
    }

    private SpriteAnalysisCache() {}

    public static void clear() {
        CACHE.clear();
    }

    public static SpriteMetrics getOrAnalyze(TextureAtlasSprite sprite) {
        SpriteContents contents = sprite.contents();
        ResourceLocation id = contents.name();
        SpriteMetrics cached = CACHE.get(id);
        if (cached != null) {
            return cached;
        }
        SpriteMetrics computed = analyze(sprite, contents);
        CACHE.putIfAbsent(id, computed);
        return computed;
    }

    private static SpriteMetrics analyze(TextureAtlasSprite sprite, SpriteContents contents) {
        float uCenter = 0.5f * (sprite.getU0() + sprite.getU1());
        float vCenter = 0.5f * (sprite.getV0() + sprite.getV1());

        NativeImage image = ((SpriteContentsAccessor) contents).optim$getOriginalImage();
        if (image == null) {
            return new SpriteMetrics(255, 255, 255, 255.0f, 1.0f, true, uCenter, vCenter);
        }

        int frameW = Math.min(contents.width(), image.getWidth());
        int frameH = Math.min(contents.height(), image.getHeight());
        boolean animated = image.getHeight() > frameH || image.getWidth() > frameW;

        if (frameW <= 0 || frameH <= 0) {
            return new SpriteMetrics(255, 255, 255, 255.0f, 1.0f, animated, uCenter, vCenter);
        }

        int totalPixels = frameW * frameH;
        int opaqueCount = 0;
        long sumR = 0, sumG = 0, sumB = 0;

        // Pass 1: Mean RGB over opaque/semi-opaque pixels & opaque pixel count
        for (int y = 0; y < frameH; y++) {
            for (int x = 0; x < frameW; x++) {
                // NativeImage.getPixelRGBA returns ABGR in little-endian integer layout
                int abgr = image.getPixelRGBA(x, y);
                int a = (abgr >>> 24) & 0xFF;
                if (a >= 128) {
                    int r = abgr & 0xFF;
                    int g = (abgr >>> 8) & 0xFF;
                    int b = (abgr >>> 16) & 0xFF;
                    sumR += r;
                    sumG += g;
                    sumB += b;
                    opaqueCount++;
                }
            }
        }

        float opaqueRatio = (float) opaqueCount / (float) totalPixels;
        if (opaqueCount == 0) {
            return new SpriteMetrics(255, 255, 255, 0.0f, 0.0f, animated, uCenter, vCenter);
        }

        double meanR = (double) sumR / opaqueCount;
        double meanG = (double) sumG / opaqueCount;
        double meanB = (double) sumB / opaqueCount;

        // Pass 2: RGB variance across opaque pixels
        double varSum = 0.0;
        for (int y = 0; y < frameH; y++) {
            for (int x = 0; x < frameW; x++) {
                int abgr = image.getPixelRGBA(x, y);
                int a = (abgr >>> 24) & 0xFF;
                if (a >= 128) {
                    double dr = (abgr & 0xFF) - meanR;
                    double dg = ((abgr >>> 8) & 0xFF) - meanG;
                    double db = ((abgr >>> 16) & 0xFF) - meanB;
                    varSum += (dr * dr + dg * dg + db * db) / 3.0;
                }
            }
        }

        float stdDev = (float) Math.sqrt(varSum / opaqueCount);

        return new SpriteMetrics(
                clampByte((int) Math.round(meanR)),
                clampByte((int) Math.round(meanG)),
                clampByte((int) Math.round(meanB)),
                stdDev,
                opaqueRatio,
                animated,
                uCenter,
                vCenter
        );
    }

    private static int clampByte(int v) {
        return v < 0 ? 0 : (Math.min(v, 255));
    }
}
