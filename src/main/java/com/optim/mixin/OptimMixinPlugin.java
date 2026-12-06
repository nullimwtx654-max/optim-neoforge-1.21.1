package com.optim.mixin;

import net.neoforged.fml.loading.LoadingModList;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Automatically detects whether Sodium is installed in the NeoForge instance:
 *  - Without Sodium: applies Optim's full vanilla renderer pipeline (Greedy Meshing,
 *    CPU Hi-Z Culling, Front-to-Back Early-Z Sort, Cutout Promotion, Face-Cone & Sub-Pixel Culling).
 *  - With Sodium 0.8.x: disables vanilla LevelRenderer/SectionCompiler mixins (avoiding Sodium's
 *    @Overwrite conflicts) and enables Optim's Sodium-native CPU Hi-Z Culler, Sub-Pixel Culler,
 *    and Cutout-to-Opaque Early-Z Promotion hooks directly on top of Sodium!
 */
public final class OptimMixinPlugin implements IMixinConfigPlugin {
    private static boolean sodiumLoaded = false;

    public static boolean isSodiumLoaded() {
        return sodiumLoaded;
    }

    @Override
    public void onLoad(String mixinPackage) {
        try {
            sodiumLoaded = LoadingModList.get() != null
                    && LoadingModList.get().getModFileById("sodium") != null;
        } catch (Throwable t) {
            sodiumLoaded = false;
        }
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        boolean isSodiumMixin = mixinClassName.contains(".mixin.sodium.");
        if (isSodiumMixin) {
            return sodiumLoaded;
        }

        // Vanilla-only chunk/level renderer mixins conflict with Sodium's @Overwrite on LevelRenderer
        if (sodiumLoaded && (
                mixinClassName.endsWith(".LevelRendererMixin")
                || mixinClassName.endsWith(".SectionCompilerMixin")
                || mixinClassName.endsWith(".RenderSectionMixin")
        )) {
            return false;
        }

        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
