package com.optim.cull;

import net.minecraft.core.SectionPos;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * Thread-safe registry mapping compiled SectionPos (as packed long) to its CPU-computed SectionMetadata.
 * Written by chunk compiler worker threads (Vanilla mode) or SodiumSectionMetadataScanner (Sodium mode);
 * read lock-free on the client render thread.
 */
public final class SectionMetadataRegistry {
    private static final ConcurrentHashMap<Long, SectionMetadata> METADATA = new ConcurrentHashMap<>(4096);

    private SectionMetadataRegistry() {}

    public static void put(SectionPos sectionPos, SectionMetadata meta) {
        if (meta == null || !meta.hasGeometry) {
            METADATA.remove(sectionPos.asLong());
        } else {
            METADATA.put(sectionPos.asLong(), meta);
        }
    }

    public static SectionMetadata get(long sectionPosLong) {
        return METADATA.get(sectionPosLong);
    }

    public static void remove(long sectionPosLong) {
        METADATA.remove(sectionPosLong);
    }

    public static void clear() {
        METADATA.clear();
    }

    public static int size() {
        return METADATA.size();
    }

    public static void forEach(BiConsumer<Long, SectionMetadata> consumer) {
        for (Map.Entry<Long, SectionMetadata> entry : METADATA.entrySet()) {
            consumer.accept(entry.getKey(), entry.getValue());
        }
    }
}
