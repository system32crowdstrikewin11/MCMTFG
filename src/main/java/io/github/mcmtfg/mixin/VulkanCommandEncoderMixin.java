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
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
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
    private void mcmtfg$maliSafeTimelineWait(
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
                "MC-MTFG: Active Mali r44p1 race-free timeline wait (target={}, current={})",
                targetIndex, this.currentSubmitIndex
            );
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer counterBuf = stack.mallocLong(1);
            int cRes = VK12.vkGetSemaphoreCounterValue(this.device.vkDevice(), this.submitSemaphore, counterBuf);
            if (cRes == VK10.VK_SUCCESS && counterBuf.get(0) >= targetIndex) {
                this.completedSubmitIndex = Math.max(this.completedSubmitIndex, counterBuf.get(0));
                cir.setReturnValue(true);
                return;
            }

            // Short bounded wait first; only recover if Mali drops/stalls a past submit
            long boundedNs = Math.min(timeoutNs, 400_000_000L);
            VkSemaphoreWaitInfo waitInfo = VkSemaphoreWaitInfo.calloc(stack)
                .sType$Default()
                .pSemaphores(stack.longs(this.submitSemaphore))
                .pValues(stack.longs(targetIndex))
                .semaphoreCount(1);

            int wRes = VK12.vkWaitSemaphores(this.device.vkDevice(), waitInfo, boundedNs);
            if (wRes == VK10.VK_SUCCESS) {
                this.completedSubmitIndex = Math.max(this.completedSubmitIndex, targetIndex);
                cir.setReturnValue(true);
                return;
            }
            if (wRes == VK10.VK_ERROR_DEVICE_LOST) {
                McmtfgMod.LOGGER.error(
                    "MC-MTFG: vkWaitSemaphores reported VK_ERROR_DEVICE_LOST | target={} | current={}",
                    targetIndex, this.currentSubmitIndex
                );
                cir.setReturnValue(false);
                return;
            }

            int afterRes = VK12.vkGetSemaphoreCounterValue(this.device.vkDevice(), this.submitSemaphore, counterBuf);
            long actual = (afterRes == VK10.VK_SUCCESS) ? counterBuf.get(0) : -1L;
            if (afterRes == VK10.VK_SUCCESS && actual >= targetIndex) {
                this.completedSubmitIndex = Math.max(this.completedSubmitIndex, actual);
                cir.setReturnValue(true);
                return;
            }

            if (afterRes == VK10.VK_SUCCESS && targetIndex < this.currentSubmitIndex) {
                VkSemaphoreSignalInfo signalInfo = VkSemaphoreSignalInfo.calloc(stack)
                    .sType$Default()
                    .semaphore(this.submitSemaphore)
                    .value(targetIndex);
                int sigRes = VK12.vkSignalSemaphore(this.device.vkDevice(), signalInfo);
                McmtfgMod.LOGGER.warn(
                    "MC-MTFG: Recovered stalled Mali timeline ({} < {}) via vkSignalSemaphore (sigRes={})",
                    actual, targetIndex, sigRes
                );
                if (sigRes == VK10.VK_SUCCESS) {
                    this.completedSubmitIndex = Math.max(this.completedSubmitIndex, targetIndex);
                    McmtfgFramePipeline.get().recordMaliTimeoutRecovery();
                    cir.setReturnValue(true);
                    return;
                }
            }

            cir.setReturnValue(this.completedSubmitIndex >= targetIndex);
        } catch (Throwable t) {
            McmtfgMod.LOGGER.error("MC-MTFG: Exception in Mali timeline wait", t);
            cir.setReturnValue(false);
        }
    }
}
