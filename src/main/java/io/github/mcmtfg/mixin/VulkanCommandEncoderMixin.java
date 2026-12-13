package io.github.mcmtfg.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import io.github.mcmtfg.McmtfgMod;
import io.github.mcmtfg.gpu.McmtfgFramePipeline;
import io.github.mcmtfg.gpu.VulkanProfileCaps;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkSemaphoreSignalInfo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.LongBuffer;

@Mixin(VulkanCommandEncoder.class)
public abstract class VulkanCommandEncoderMixin {
    @Shadow @Final private VulkanDevice device;
    @Shadow @Final private long submitSemaphore;
    @Shadow private long currentSubmitIndex;
    @Shadow private long completedSubmitIndex;

    @Unique private boolean mcmtfg$loggedMaliWaitHook = false;

    @Inject(method = "awaitSubmitCompletion", at = @At("HEAD"), cancellable = true)
    private void mcmtfg$maliSerializedFrameDrain(
        long targetIndex,
        long timeoutNs,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (!VulkanProfileCaps.isProprietaryMali() || timeoutNs < 1_000_000_000L) {
            return;
        }
        if (targetIndex == this.currentSubmitIndex) {
            return;
        }
        if (!mcmtfg$loggedMaliWaitHook) {
            mcmtfg$loggedMaliWaitHook = true;
            McmtfgMod.LOGGER.info(
                "MC-MTFG: Active Mali r44p1 serialized CSF drain (target={}, current={})",
                targetIndex, this.currentSubmitIndex
            );
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer counterBuf = stack.mallocLong(1);
            int idleRes = VK10.vkDeviceWaitIdle(this.device.vkDevice());
            if (idleRes != VK10.VK_SUCCESS) {
                McmtfgMod.LOGGER.error(
                    "MC-MTFG: Mali vkDeviceWaitIdle failed (res={}) | target={} | current={} | completed={}",
                    idleRes, targetIndex, this.currentSubmitIndex, this.completedSubmitIndex
                );
                cir.setReturnValue(false);
                return;
            }

            int cRes = VK12.vkGetSemaphoreCounterValue(this.device.vkDevice(), this.submitSemaphore, counterBuf);
            if (cRes == VK10.VK_SUCCESS) {
                long actual = counterBuf.get(0);
                if (actual >= targetIndex) {
                    this.completedSubmitIndex = Math.max(this.completedSubmitIndex, actual);
                    cir.setReturnValue(true);
                    return;
                }
                if (targetIndex < this.currentSubmitIndex) {
                    VkSemaphoreSignalInfo signalInfo = VkSemaphoreSignalInfo.calloc(stack)
                        .sType$Default()
                        .semaphore(this.submitSemaphore)
                        .value(targetIndex);
                    int sigRes = VK12.vkSignalSemaphore(this.device.vkDevice(), signalInfo);
                    McmtfgMod.LOGGER.warn(
                        "MC-MTFG: Mali counter lagged after idle ({} < {}); host-signaled (sigRes={})",
                        actual, targetIndex, sigRes
                    );
                    if (sigRes == VK10.VK_SUCCESS) {
                        this.completedSubmitIndex = Math.max(this.completedSubmitIndex, targetIndex);
                        McmtfgFramePipeline.get().recordMaliTimeoutRecovery();
                        cir.setReturnValue(true);
                        return;
                    }
                }
            }

            if (this.completedSubmitIndex >= targetIndex) {
                cir.setReturnValue(true);
                return;
            }
            cir.setReturnValue(false);
        } catch (Throwable t) {
            McmtfgMod.LOGGER.error("MC-MTFG: Exception in Mali serialized CSF drain", t);
            cir.setReturnValue(false);
        }
    }
}
