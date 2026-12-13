package io.github.mcmtfg.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VulkanGpuSurface.class)
public class VkGpuSurfaceMixin {
    @Inject(
        method = "configure",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;preTransform(I)Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;",
            shift = At.Shift.AFTER
        )
    )
    public void mcmtfg$patchSwapchain(
        CallbackInfo ci,
        @Local(name = "swapchainCreateInfo") VkSwapchainCreateInfoKHR swapchainCreateInfo
    ) {
        swapchainCreateInfo.preTransform(KHRSurface.VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR);
        int usage = swapchainCreateInfo.imageUsage();
        swapchainCreateInfo.imageUsage(usage | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT);
    }
}
