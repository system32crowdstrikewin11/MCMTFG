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
        if (this.completedSubmitIndex >= targetIndex) {
            cir.setReturnValue(true);
            return;
        }
        if (targetIndex == this.currentSubmitIndex) {
            return;
        }
        if (!mcmtfg$loggedMaliWaitHook) {
            mcmtfg$loggedMaliWaitHook = true;
            McmtfgMod.LOGGER.info(
                "MC-MTFG: Active Mali r44p1 polled timeline-semaphore wait (target={}, current={})",
                targetIndex, this.currentSubmitIndex
            );
        }

        long startNs = System.nanoTime();
        long deadlineNs = startNs + timeoutNs;
        long lastCounter = -1L;
        long lastProgressNs = startNs;
        boolean triedIdleRecovery = false;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer counterBuf = stack.mallocLong(1);
            VkSemaphoreWaitInfo waitInfo = VkSemaphoreWaitInfo.calloc(stack)
                .sType$Default()
                .pSemaphores(stack.longs(this.submitSemaphore))
                .pValues(stack.longs(targetIndex))
                .semaphoreCount(1);

            while (true) {
                long nowNs = System.nanoTime();
                int cRes = VK12.vkGetSemaphoreCounterValue(this.device.vkDevice(), this.submitSemaphore, counterBuf);
                if (cRes == VK10.VK_SUCCESS) {
                    long actual = counterBuf.get(0);
                    if (actual >= targetIndex) {
                        this.completedSubmitIndex = Math.max(this.completedSubmitIndex, actual);
                        cir.setReturnValue(true);
                        return;
                    }
                    if (actual != lastCounter) {
                        lastCounter = actual;
                        lastProgressNs = nowNs;
                    }
                }

                if (!triedIdleRecovery && (nowNs - lastProgressNs) >= 400_000_000L) {
                    triedIdleRecovery = true;
                    int idleRes = VK10.vkDeviceWaitIdle(this.device.vkDevice());
                    int postRes = VK12.vkGetSemaphoreCounterValue(this.device.vkDevice(), this.submitSemaphore, counterBuf);
                    long postVal = (postRes == VK10.VK_SUCCESS) ? counterBuf.get(0) : -1L;
                    McmtfgMod.LOGGER.warn(
                        "MC-MTFG: Mali stall >400ms | vkDeviceWaitIdle res={} | target={} | counter={} -> {} (res={}) | current={}",
                        idleRes, targetIndex, lastCounter, postVal, postRes, this.currentSubmitIndex
                    );

                    if (idleRes != VK10.VK_SUCCESS) {
                        McmtfgMod.LOGGER.error("MC-MTFG: Mali device fault during stall recovery (idleRes={})", idleRes);
                        cir.setReturnValue(false);
                        return;
                    }
                    if (postRes == VK10.VK_SUCCESS && postVal >= targetIndex) {
                        this.completedSubmitIndex = Math.max(this.completedSubmitIndex, postVal);
                        McmtfgFramePipeline.get().recordMaliTimeoutRecovery();
                        cir.setReturnValue(true);
                        return;
                    }
                    if (postRes == VK10.VK_SUCCESS && postVal < targetIndex && targetIndex < this.currentSubmitIndex) {
                        VkSemaphoreSignalInfo signalInfo = VkSemaphoreSignalInfo.calloc(stack)
                            .sType$Default()
                            .semaphore(this.submitSemaphore)
                            .value(targetIndex);
                        int sigRes = VK12.vkSignalSemaphore(this.device.vkDevice(), signalInfo);
                        McmtfgMod.LOGGER.warn(
                            "MC-MTFG: Mali dropped timeline signal after idle; host-signaled {} -> {} (sigRes={})",
                            postVal, targetIndex, sigRes
                        );
                        if (sigRes == VK10.VK_SUCCESS) {
                            this.completedSubmitIndex = Math.max(this.completedSubmitIndex, targetIndex);
                            McmtfgFramePipeline.get().recordMaliTimeoutRecovery();
                            cir.setReturnValue(true);
                            return;
                        }
                    }
                }

                long remaining = deadlineNs - System.nanoTime();
                if (remaining <= 0L) {
                    break;
                }

                long sliceNs = Math.min(remaining, 50_000_000L);
                int wRes = VK12.vkWaitSemaphores(this.device.vkDevice(), waitInfo, sliceNs);
                if (wRes == VK10.VK_SUCCESS) {
                    this.completedSubmitIndex = Math.max(this.completedSubmitIndex, targetIndex);
                    cir.setReturnValue(true);
                    return;
                }
                if (wRes != VK10.VK_TIMEOUT) {
                    McmtfgMod.LOGGER.error("MC-MTFG: Mali vkWaitSemaphores error res={}", wRes);
                    cir.setReturnValue(false);
                    return;
                }
            }

            int finalRes = VK12.vkGetSemaphoreCounterValue(this.device.vkDevice(), this.submitSemaphore, counterBuf);
            long finalVal = (finalRes == VK10.VK_SUCCESS) ? counterBuf.get(0) : -1L;
            McmtfgMod.LOGGER.warn(
                "MC-MTFG: Mali timeline wait timed out after {}ms | target={} | counter={} (res={}) | current={} | completed={}",
                (System.nanoTime() - startNs) / 1_000_000L, targetIndex, finalVal, finalRes,
                this.currentSubmitIndex, this.completedSubmitIndex
            );
            cir.setReturnValue(false);
        } catch (Throwable t) {
            McmtfgMod.LOGGER.error("MC-MTFG: Exception in Mali timeline wait", t);
            cir.setReturnValue(false);
        }
    }
}
