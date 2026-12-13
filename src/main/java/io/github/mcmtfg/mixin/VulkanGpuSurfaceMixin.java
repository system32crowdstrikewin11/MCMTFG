package io.github.mcmtfg.mixin;

import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanUtils;
import io.github.mcmtfg.McmtfgMod;
import io.github.mcmtfg.gpu.McmtfgFramePipeline;
import io.github.mcmtfg.gpu.VulkanProfileCaps;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

@Mixin(VulkanGpuSurface.class)
public abstract class VulkanGpuSurfaceMixin {
    @Shadow @Final private VulkanDevice device;
    @Shadow private int swapchainWidth;
    @Shadow private int swapchainHeight;

    @Unique private boolean mcmtfg$loggedPresentModes = false;
    @Unique private boolean mcmtfg$loggedSurfaceLost = false;

    @Inject(method = "supportedPresentModes", at = @At("RETURN"), cancellable = true)
    private void mcmtfg$filterMailboxOnMali(CallbackInfoReturnable<Collection<GpuSurface.PresentMode>> cir) {
        if (!VulkanProfileCaps.isProprietaryMali()) {
            return;
        }
        Collection<GpuSurface.PresentMode> original = cir.getReturnValue();
        if (original == null) {
            return;
        }
        List<GpuSurface.PresentMode> filtered = new ArrayList<>(original.size());
        boolean removedMailbox = false;
        for (GpuSurface.PresentMode mode : original) {
            if (mode != null && mode.name().toUpperCase(Locale.ROOT).contains("MAILBOX")) {
                removedMailbox = true;
            } else {
                filtered.add(mode);
            }
        }
        if (!mcmtfg$loggedPresentModes) {
            mcmtfg$loggedPresentModes = true;
            McmtfgMod.LOGGER.info(
                "MC-MTFG: Mali present modes raw={} -> filtered={}",
                original, (removedMailbox && !filtered.isEmpty()) ? filtered : original
            );
        }
        if (removedMailbox && !filtered.isEmpty()) {
            cir.setReturnValue(filtered);
        }
    }

    @Inject(method = "blitFromTexture", at = @At("HEAD"), cancellable = true)
    private void mcmtfg$onPreBlitToSwapchain(
        CommandEncoderBackend encoder,
        GpuTextureView view,
        CallbackInfo ci
    ) {
        if (encoder instanceof VulkanCommandEncoder vkEnc && view != null) {
            GpuTexture rawTex = view.texture();
            if (rawTex instanceof VulkanGpuTexture vkTex) {
                long imgView = (view instanceof VulkanGpuTextureView vkView) ? vkView.vkImageView() : 0L;
                boolean intercepted = McmtfgFramePipeline.get().onPreSwapchainBlit(
                    (VulkanGpuSurface) (Object) this,
                    this.device,
                    vkEnc,
                    vkTex.vkImage(),
                    imgView,
                    view.getWidth(0),
                    view.getHeight(0),
                    this.swapchainWidth,
                    this.swapchainHeight
                );
                if (intercepted) {
                    ci.cancel();
                }
            }
        }
    }

    @Inject(method = "present", at = @At("HEAD"), cancellable = true)
    private void mcmtfg$onPresent(CallbackInfo ci) {
        if (McmtfgFramePipeline.get().onPresent((VulkanGpuSurface) (Object) this, this.device)) {
            ci.cancel();
        }
    }

    @Redirect(
        method = "present",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanUtils;crashIfFailure(Lcom/mojang/renderpearl/backend/vulkan/VulkanDevice;ILjava/lang/String;)V"
        )
    )
    private void mcmtfg$handlePresentResult(VulkanDevice dev, int result, String message) {
        if (result == KHRSurface.VK_ERROR_SURFACE_LOST_KHR
            || result == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
            if (!mcmtfg$loggedSurfaceLost) {
                mcmtfg$loggedSurfaceLost = true;
                McmtfgMod.LOGGER.warn(
                    "MC-MTFG: Absorbed Vulkan present surface/swapchain loss (res={})",
                    result
                );
            }
            return;
        }
        VulkanUtils.crashIfFailure(dev, result, message);
    }
}
