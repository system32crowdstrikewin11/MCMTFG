package io.github.mcmtfg.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import io.github.mcmtfg.McmtfgMod;
import io.github.mcmtfg.gpu.McmtfgFramePipeline;
import io.github.mcmtfg.gpu.VulkanProfileCaps;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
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

    @Inject(method = "awaitSubmitCompletion", at = @At("RETURN"), cancellable = true)
    private void mcmtfg$recoverMaliSemaphoreTimeout(
        long targetIndex,
        long timeoutNs,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (Boolean.TRUE.equals(cir.getReturnValue()) || !VulkanProfileCaps.isProprietaryMali()) {
            return;
        }
        if (timeoutNs < 1_000_000_000L) {
            return;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer counterBuf = stack.mallocLong(1);
            int res = VK12.vkGetSemaphoreCounterValue(this.device.vkDevice(), this.submitSemaphore, counterBuf);
            long actual = (res == VK10.VK_SUCCESS) ? counterBuf.get(0) : -1L;

            McmtfgMod.LOGGER.warn(
                "MC-MTFG: Mali r44p1 vkWaitSemaphores timeout | target={} | counter={} (res={}) | currentSubmit={} | completed={}",
                targetIndex, actual, res, this.currentSubmitIndex, this.completedSubmitIndex
            );

            // Case 1: Missed wakeup in libGLES_mali.so — GPU already finished targetIndex
            if (res == VK10.VK_SUCCESS && actual >= targetIndex) {
                this.completedSubmitIndex = actual;
                McmtfgFramePipeline.get().recordMaliTimeoutRecovery();
                McmtfgMod.LOGGER.info("MC-MTFG: Recovered Mali missed timeline wakeup (counter={})", actual);
                cir.setReturnValue(true);
                return;
            }

            // Case 2: On the final 1s retry, flush via vkQueueWaitIdle to break Mali timeline stall
            if (timeoutNs <= 1_500_000_000L) {
                McmtfgMod.LOGGER.warn("MC-MTFG: Attempting graphicsQueue.waitIdle() recovery on Mali r44p1...");
                this.device.graphicsQueue().waitIdle();
                int res2 = VK12.vkGetSemaphoreCounterValue(this.device.vkDevice(), this.submitSemaphore, counterBuf);
                long actual2 = (res2 == VK10.VK_SUCCESS) ? counterBuf.get(0) : -1L;
                McmtfgMod.LOGGER.warn(
                    "MC-MTFG: After waitIdle() | target={} | counter={} (res={})",
                    targetIndex, actual2, res2
                );
                if (res2 == VK10.VK_SUCCESS && actual2 >= targetIndex) {
                    this.completedSubmitIndex = actual2;
                    McmtfgFramePipeline.get().recordMaliTimeoutRecovery();
                    cir.setReturnValue(true);
                }
            }
        } catch (Throwable t) {
            McmtfgMod.LOGGER.error("MC-MTFG: Mali semaphore recovery failed", t);
        }
    }
}
