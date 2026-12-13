package io.github.mcmtfg.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import io.github.mcmtfg.McmtfgMod;
import io.github.mcmtfg.gpu.McmtfgFramePipeline;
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
    @Unique private int mcmtfg$loggedPostIdleCatchup = 0;

    @Inject(method = "awaitSubmitCompletion", at = @At("HEAD"), cancellable = true)
    private void mcmtfg$maliSerializedQueueDrain(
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
                "MC-MTFG: Active Mali r44p1 serialized graphicsQueue drain + safe wait (target={}, current={})",
                targetIndex, this.currentSubmitIndex
            );
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer counterBuf = stack.mallocLong(1);
            this.device.graphicsQueue().waitIdle();

            int cRes = VK12.vkGetSemaphoreCounterValue(this.device.vkDevice(), this.submitSemaphore, counterBuf);
            if (cRes != VK10.VK_SUCCESS) {
                McmtfgMod.LOGGER.error(
                    "MC-MTFG: Mali vkGetSemaphoreCounterValue failed after queue idle (res={}) | target={} | current={}",
                    cRes, targetIndex, this.currentSubmitIndex
                );
                cir.setReturnValue(false);
                return;
            }

            long actual = counterBuf.get(0);
            if (actual >= targetIndex) {
                this.completedSubmitIndex = Math.max(this.completedSubmitIndex, actual);
                cir.setReturnValue(true);
                return;
            }

            // Do NOT host-signal immediately; let Mali's event thread deliver the pending signal
            long waitStartNs = System.nanoTime();
            long waitBudgetNs = Math.min(timeoutNs, 2_000_000_000L);
            long deadlineNs = waitStartNs + waitBudgetNs;
            VkSemaphoreWaitInfo waitInfo = VkSemaphoreWaitInfo.calloc(stack)
                .sType$Default()
                .pSemaphores(stack.longs(this.submitSemaphore))
                .pValues(stack.longs(targetIndex))
                .semaphoreCount(1);

            while (true) {
                long remaining = deadlineNs - System.nanoTime();
                if (remaining <= 0L) {
                    break;
                }
                long sliceNs = Math.min(remaining, 50_000_000L);
                int wRes = VK12.vkWaitSemaphores(this.device.vkDevice(), waitInfo, sliceNs);
                if (wRes == VK10.VK_SUCCESS) {
                    long waitedMs = (System.nanoTime() - waitStartNs) / 1_000_000L;
                    if (mcmtfg$loggedPostIdleCatchup < 5) {
                        mcmtfg$loggedPostIdleCatchup++;
                        McmtfgMod.LOGGER.info(
                            "MC-MTFG: Mali timeline caught up after waitIdle in {}ms (actual={} -> target={}, current={})",
                            waitedMs, actual, targetIndex, this.currentSubmitIndex
                        );
                    }
                    this.completedSubmitIndex = Math.max(this.completedSubmitIndex, targetIndex);
                    McmtfgFramePipeline.get().recordMaliTimeoutRecovery();
                    cir.setReturnValue(true);
                    return;
                }
                if (wRes != VK10.VK_TIMEOUT) {
                    McmtfgMod.LOGGER.error(
                        "MC-MTFG: Mali vkWaitSemaphores failed after queue idle (wRes={}) | actual={} | target={} | current={}",
                        wRes, actual, targetIndex, this.currentSubmitIndex
                    );
                    cir.setReturnValue(false);
                    return;
                }
            }

            int postRes = VK12.vkGetSemaphoreCounterValue(this.device.vkDevice(), this.submitSemaphore, counterBuf);
            long postVal = (postRes == VK10.VK_SUCCESS) ? counterBuf.get(0) : -1L;
            McmtfgMod.LOGGER.warn(
                "MC-MTFG: Mali timeline remained stuck after waitIdle + {}ms wait | counter={} -> {} (res={}) | target={} | current={} | completed={}",
                waitBudgetNs / 1_000_000L, actual, postVal, postRes, targetIndex, this.currentSubmitIndex, this.completedSubmitIndex
            );
            cir.setReturnValue(postRes == VK10.VK_SUCCESS && postVal >= targetIndex);
        } catch (Throwable t) {
            McmtfgMod.LOGGER.error("MC-MTFG: Exception in Mali serialized queue drain", t);
            cir.setReturnValue(false);
        }
    }
}
