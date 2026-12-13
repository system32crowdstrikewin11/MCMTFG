package io.github.mcmtfg.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import io.github.mcmtfg.McmtfgMod;
import io.github.mcmtfg.gpu.VulkanProfileCaps;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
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
    private void mcmtfg$maliTightenedTimelineWait(
        long targetIndex,
        long timeoutNs,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (!VulkanProfileCaps.isProprietaryMali() || timeoutNs < 1_000_000_000L) {
            return;
        }

        // Tighten in-flight depth by 1 on Mali without waiting on unsubmitted currentSubmitIndex
        long waitTarget = targetIndex;
        if (targetIndex < this.currentSubmitIndex && this.currentSubmitIndex > 1L) {
            waitTarget = Math.max(targetIndex, this.currentSubmitIndex - 1L);
        }

        if (!mcmtfg$loggedMaliWaitHook) {
            mcmtfg$loggedMaliWaitHook = true;
            McmtfgMod.LOGGER.info(
                "MC-MTFG: Active Mali r44p1 tightened timeline wait (origTarget={}, waitTarget={}, current={})",
                targetIndex, waitTarget, this.currentSubmitIndex
            );
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer counterBuf = stack.mallocLong(1);
            int cRes = VK12.vkGetSemaphoreCounterValue(this.device.vkDevice(), this.submitSemaphore, counterBuf);
            if (cRes == VK10.VK_SUCCESS && counterBuf.get(0) >= waitTarget) {
                this.completedSubmitIndex = Math.max(this.completedSubmitIndex, counterBuf.get(0));
                cir.setReturnValue(true);
                return;
            }
            if (cRes != VK10.VK_SUCCESS) {
                McmtfgMod.LOGGER.error(
                    "MC-MTFG: vkGetSemaphoreCounterValue failed (cRes={}) | waitTarget={} | current={}",
                    cRes, waitTarget, this.currentSubmitIndex
                );
                cir.setReturnValue(false);
                return;
            }

            long startNs = System.nanoTime();
            long maxBudgetNs = Math.min(timeoutNs, 6_000_000_000L);
            long deadlineNs = startNs + maxBudgetNs;
            VkSemaphoreWaitInfo waitInfo = VkSemaphoreWaitInfo.calloc(stack)
                .sType$Default()
                .pSemaphores(stack.longs(this.submitSemaphore))
                .pValues(stack.longs(waitTarget))
                .semaphoreCount(1);

            int sliceNum = 0;
            while (true) {
                long remaining = deadlineNs - System.nanoTime();
                if (remaining <= 0L) {
                    break;
                }
                long sliceNs = Math.min(remaining, 1_000_000_000L);
                int wRes = VK12.vkWaitSemaphores(this.device.vkDevice(), waitInfo, sliceNs);
                if (wRes == VK10.VK_SUCCESS) {
                    long waitedMs = (System.nanoTime() - startNs) / 1_000_000L;
                    if (waitedMs >= 400L) {
                        McmtfgMod.LOGGER.info(
                            "MC-MTFG: Slow Mali frame completed cleanly in {}ms (waitTarget={}, current={})",
                            waitedMs, waitTarget, this.currentSubmitIndex
                        );
                    }
                    this.completedSubmitIndex = Math.max(this.completedSubmitIndex, waitTarget);
                    cir.setReturnValue(true);
                    return;
                }
                if (wRes != VK10.VK_TIMEOUT) {
                    McmtfgMod.LOGGER.error(
                        "MC-MTFG: Mali vkWaitSemaphores failed (wRes={}) | waitTarget={} | current={} | completed={}",
                        wRes, waitTarget, this.currentSubmitIndex, this.completedSubmitIndex
                    );
                    cir.setReturnValue(false);
                    return;
                }
                sliceNum++;
                int midRes = VK12.vkGetSemaphoreCounterValue(this.device.vkDevice(), this.submitSemaphore, counterBuf);
                long midVal = (midRes == VK10.VK_SUCCESS) ? counterBuf.get(0) : -1L;
                McmtfgMod.LOGGER.warn(
                    "MC-MTFG: Mali frame wait {}s | counter={} (res={}) | origTarget={} | waitTarget={} | current={}",
                    sliceNum, midVal, midRes, targetIndex, waitTarget, this.currentSubmitIndex
                );
                if (midRes == VK10.VK_SUCCESS && midVal >= targetIndex) {
                    // Original target already satisfied; don't block the engine if only waitTarget is still running
                    this.completedSubmitIndex = Math.max(this.completedSubmitIndex, midVal);
                    cir.setReturnValue(true);
                    return;
                }
            }

            int postRes = VK12.vkGetSemaphoreCounterValue(this.device.vkDevice(), this.submitSemaphore, counterBuf);
            long postVal = (postRes == VK10.VK_SUCCESS) ? counterBuf.get(0) : -1L;
            McmtfgMod.LOGGER.error(
                "MC-MTFG: Mali timeline timed out after {}ms | counter={} (res={}) | origTarget={} | waitTarget={} | current={}",
                maxBudgetNs / 1_000_000L, postVal, postRes, targetIndex, waitTarget, this.currentSubmitIndex
            );
            cir.setReturnValue(postRes == VK10.VK_SUCCESS && postVal >= targetIndex);
        } catch (Throwable t) {
            McmtfgMod.LOGGER.error("MC-MTFG: Exception in Mali timeline wait", t);
            cir.setReturnValue(false);
        }
    }
}
