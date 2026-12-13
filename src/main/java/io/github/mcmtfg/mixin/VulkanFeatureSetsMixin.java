package io.github.mcmtfg.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import io.github.mcmtfg.McmtfgMod;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.File;
import java.util.HashSet;
import java.util.Set;

import static com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets.*;

@Mixin(VulkanFeatureSets.class)
public class VulkanFeatureSetsMixin {
    @Shadow @Final @Mutable
    public static FeatureSet REQUIRED_FEATURESET;

    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void mcmtfg$relaxMaliFeatureSet(CallbackInfo ci) {
        REQUIRED_FEATURESET = new FeatureSet(
            "Minecraft base required (MC-MTFG Mali-safe)",
            Set.of("VK_KHR_synchronization2", "VK_KHR_swapchain"),
            Set.of(
                new VulkanFeature(VK10_FEATURES_STRUCT, "drawIndirectFirstInstance"),
                new VulkanFeature(VK10_FEATURES_STRUCT, "multiDrawIndirect"),
                new VulkanFeature(VK10_FEATURES_STRUCT, "samplerAnisotropy"),
                new VulkanFeature(VK11_FEATURES_STRUCT, "shaderDrawParameters"),
                new VulkanFeature(VK12_FEATURES_STRUCT, "timelineSemaphore"),
                new VulkanFeature(VK12_FEATURES_STRUCT, "hostQueryReset"),
                new VulkanFeature(SYNC2_FEATURES_STRUCT, "synchronization2")
            )
        );
        McmtfgMod.LOGGER.info("MC-MTFG: Applied Mali-safe Vulkan FeatureSet (kept multiDrawIndirect, dropped vertex_attribute_divisor)");
    }

    @Inject(method = "optionalFeatureSets", at = @At("RETURN"), cancellable = true)
    private static void mcmtfg$customizeOptionalFeatureSets(CallbackInfoReturnable<Set<FeatureSet>> cir) {
        Set<FeatureSet> orig = cir.getReturnValue();
        if (orig == null) {
            return;
        }
        Set<FeatureSet> updated = new HashSet<>(orig);
        if (new File("/dev/mali0").exists() && updated.remove(CALIBRATED_TIMESTAMP_FEATURESET)) {
            McmtfgMod.LOGGER.info("MC-MTFG: Disabled optional Calibrated Timestamps on Mali for CSF stability");
        }
        updated.add(new FeatureSet(
            "MC-MTFG Zero-Copy AHB",
            Set.of("VK_ANDROID_external_memory_android_hardware_buffer", "VK_EXT_queue_family_foreign"),
            Set.of()
        ));
        cir.setReturnValue(updated);
    }
}
