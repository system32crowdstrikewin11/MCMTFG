package io.github.mcmtfg.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDebug;
import io.github.mcmtfg.McmtfgMod;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

import java.util.Set;

@Mixin(VulkanDebug.class)
public interface VulkanDebugMixin {
    /**
     * @author MC-MTFG (adapted from VulkanFixes CC0)
     * @reason Android vendor Vulkan drivers fail or stall on debug utils labels.
     */
    @Overwrite
    static VulkanDebug create(final int verbosity, final boolean wantsDebugLabels,
                              final Set<String> availableExtensions, final Set<String> enabledExtensions) {
        McmtfgMod.LOGGER.info("MC-MTFG: Using disabled VulkanDebug for Android driver stability");
        return new VulkanDebug.Disabled();
    }
}
