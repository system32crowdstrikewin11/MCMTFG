package io.github.mcmtfg.mixin;

import io.github.mcmtfg.McmtfgMod;
import io.github.mcmtfg.gpu.VulkanProfileCaps;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkTimelineSemaphoreSubmitInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;

@Mixin(targets = "com.mojang.renderpearl.backend.vulkan.VulkanQueue$Submission")
public abstract class VulkanQueueSubmissionMixin {
    @Shadow private boolean closed;

    @Unique private static volatile boolean mcmtfg$initDone = false;
    @Unique private static volatile boolean mcmtfg$initOk = false;
    @Unique private static Field mcmtfg$fStages;
    @Unique private static Field mcmtfg$fQueueOuter;
    @Unique private static Field mcmtfg$fVkQueue;
    @Unique private static Field mcmtfg$fWaits;
    @Unique private static Field mcmtfg$fCmdBufs;
    @Unique private static Field mcmtfg$fSignals;
    @Unique private static Field mcmtfg$fSem;
    @Unique private static Field mcmtfg$fVal;
    @Unique private static Field mcmtfg$fStageMask;
    @Unique private static int mcmtfg$loggedSubmits = 0;

    @Unique
    private static void mcmtfg$ensureReflect(Object submission) {
        if (mcmtfg$initDone) {
            return;
        }
        synchronized (VulkanQueueSubmissionMixin.class) {
            if (mcmtfg$initDone) {
                return;
            }
            try {
                Class<?> subCls = submission.getClass();
                mcmtfg$fStages = subCls.getDeclaredField("stages");
                mcmtfg$fStages.setAccessible(true);
                mcmtfg$fQueueOuter = subCls.getDeclaredField("this$0");
                mcmtfg$fQueueOuter.setAccessible(true);

                Object queueObj = mcmtfg$fQueueOuter.get(submission);
                mcmtfg$fVkQueue = queueObj.getClass().getDeclaredField("vkQueue");
                mcmtfg$fVkQueue.setAccessible(true);

                Class<?> stageCls = Class.forName(
                    "com.mojang.renderpearl.backend.vulkan.VulkanQueue$Submission$SubmitStage",
                    false, subCls.getClassLoader()
                );
                mcmtfg$fWaits = stageCls.getDeclaredField("waits");
                mcmtfg$fWaits.setAccessible(true);
                mcmtfg$fCmdBufs = stageCls.getDeclaredField("commandBuffers");
                mcmtfg$fCmdBufs.setAccessible(true);
                mcmtfg$fSignals = stageCls.getDeclaredField("signals");
                mcmtfg$fSignals.setAccessible(true);

                Class<?> opCls = Class.forName(
                    "com.mojang.renderpearl.backend.vulkan.VulkanQueue$Submission$SemaphoreOp",
                    false, subCls.getClassLoader()
                );
                mcmtfg$fSem = opCls.getDeclaredField("vkSemaphore");
                mcmtfg$fSem.setAccessible(true);
                mcmtfg$fVal = opCls.getDeclaredField("value");
                mcmtfg$fVal.setAccessible(true);
                mcmtfg$fStageMask = opCls.getDeclaredField("stageMask");
                mcmtfg$fStageMask.setAccessible(true);

                mcmtfg$initOk = true;
                McmtfgMod.LOGGER.info("MC-MTFG: Active Mali vkQueueSubmit (VK1.0 + TimelineInfo) override for vkQueueSubmit2KHR");
            } catch (Throwable t) {
                McmtfgMod.LOGGER.error("MC-MTFG: Failed to init VulkanQueueSubmissionMixin reflection; falling back", t);
                mcmtfg$initOk = false;
            } finally {
                mcmtfg$initDone = true;
            }
        }
    }

    @Unique
    private static int mcmtfg$toVk1StageMask(long s2) {
        int s1 = (int) (s2 & 0x0001FFFFL);
        if ((s2 & ((1L << 32) | (1L << 33) | (1L << 34) | (1L << 35))) != 0L) {
            s1 |= VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
        }
        if ((s2 & ~0x0000000F_0001FFFFL) != 0L) {
            s1 |= VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
        }
        if (s1 == 0) {
            s1 = VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
        }
        return s1;
    }

    @Inject(method = "close", at = @At("HEAD"), cancellable = true)
    private void mcmtfg$maliVk1QueueSubmit(CallbackInfo ci) {
        if (!VulkanProfileCaps.isProprietaryMali()) {
            return;
        }
        mcmtfg$ensureReflect(this);
        if (!mcmtfg$initOk) {
            return;
        }

        try {
            List<?> rawStages = (List<?>) mcmtfg$fStages.get(this);
            VkQueue vkQueue = (VkQueue) mcmtfg$fVkQueue.get(mcmtfg$fQueueOuter.get(this));

            List<Object> activeStages = new ArrayList<>(rawStages.size());
            for (int i = 0; i < rawStages.size(); i++) {
                Object st = rawStages.get(i);
                List<?> w = (List<?>) mcmtfg$fWaits.get(st);
                List<?> cb = (List<?>) mcmtfg$fCmdBufs.get(st);
                List<?> s = (List<?>) mcmtfg$fSignals.get(st);
                if (!w.isEmpty() || !cb.isEmpty() || !s.isEmpty()) {
                    activeStages.add(st);
                }
            }

            if (activeStages.isEmpty()) {
                this.closed = true;
                ci.cancel();
                return;
            }

            boolean logLayout = mcmtfg$loggedSubmits < 4;
            StringBuilder layoutLog = logLayout ? new StringBuilder() : null;

            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkSubmitInfo.Buffer submits = VkSubmitInfo.calloc(activeStages.size(), stack);

                for (int i = 0; i < activeStages.size(); i++) {
                    Object st = activeStages.get(i);
                    List<?> waits = (List<?>) mcmtfg$fWaits.get(st);
                    List<?> cbs = (List<?>) mcmtfg$fCmdBufs.get(st);
                    List<?> signals = (List<?>) mcmtfg$fSignals.get(st);

                    VkSubmitInfo si = submits.get(i);
                    si.sType$Default();

                    boolean hasTimeline = false;
                    LongBuffer pWaitVals = null;
                    LongBuffer pSigVals = null;

                    if (logLayout) {
                        layoutLog.append("[s").append(i)
                            .append(":w=").append(waits.size())
                            .append(",cb=").append(cbs.size())
                            .append(",sig=").append(signals.size());
                    }

                    if (!waits.isEmpty()) {
                        int n = waits.size();
                        LongBuffer pWaitSems = stack.mallocLong(n);
                        IntBuffer pWaitStages = stack.mallocInt(n);
                        pWaitVals = stack.mallocLong(n);
                        for (int j = 0; j < n; j++) {
                            Object op = waits.get(j);
                            long sem = mcmtfg$fSem.getLong(op);
                            long val = mcmtfg$fVal.getLong(op);
                            long mask = mcmtfg$fStageMask.getLong(op);
                            pWaitSems.put(j, sem);
                            pWaitVals.put(j, val);
                            pWaitStages.put(j, mcmtfg$toVk1StageMask(mask));
                            if (val != 0L) {
                                hasTimeline = true;
                            }
                            if (logLayout) {
                                layoutLog.append(" W(v=").append(val).append(",m=0x").append(Long.toHexString(mask)).append(')');
                            }
                        }
                        si.waitSemaphoreCount(n);
                        si.pWaitSemaphores(pWaitSems);
                        si.pWaitDstStageMask(pWaitStages);
                    }

                    if (!cbs.isEmpty()) {
                        int n = cbs.size();
                        PointerBuffer pCbs = stack.mallocPointer(n);
                        for (int j = 0; j < n; j++) {
                            pCbs.put(j, (VkCommandBuffer) cbs.get(j));
                        }
                        si.pCommandBuffers(pCbs);
                    }

                    if (!signals.isEmpty()) {
                        int n = signals.size();
                        LongBuffer pSigSems = stack.mallocLong(n);
                        pSigVals = stack.mallocLong(n);
                        for (int j = 0; j < n; j++) {
                            Object op = signals.get(j);
                            long sem = mcmtfg$fSem.getLong(op);
                            long val = mcmtfg$fVal.getLong(op);
                            long mask = mcmtfg$fStageMask.getLong(op);
                            pSigSems.put(j, sem);
                            pSigVals.put(j, val);
                            if (val != 0L) {
                                hasTimeline = true;
                            }
                            if (logLayout) {
                                layoutLog.append(" S(v=").append(val).append(",m=0x").append(Long.toHexString(mask)).append(')');
                            }
                        }
                        si.pSignalSemaphores(pSigSems);
                    }

                    if (hasTimeline) {
                        VkTimelineSemaphoreSubmitInfo tsInfo = VkTimelineSemaphoreSubmitInfo.calloc(stack)
                            .sType$Default();
                        if (pWaitVals != null) {
                            tsInfo.pWaitSemaphoreValues(pWaitVals);
                        }
                        if (pSigVals != null) {
                            tsInfo.pSignalSemaphoreValues(pSigVals);
                        }
                        si.pNext(tsInfo.address());
                    }

                    if (logLayout) {
                        layoutLog.append("] ");
                    }
                }

                int res = VK10.vkQueueSubmit(vkQueue, submits, VK10.VK_NULL_HANDLE);
                if (res != VK10.VK_SUCCESS) {
                    McmtfgMod.LOGGER.error("MC-MTFG: vkQueueSubmit failed with VkResult={}", res);
                } else if (logLayout) {
                    mcmtfg$loggedSubmits++;
                    McmtfgMod.LOGGER.info("MC-MTFG: Submit #{} layout -> {}", mcmtfg$loggedSubmits, layoutLog.toString().trim());
                }
            }

            this.closed = true;
            ci.cancel();
        } catch (Throwable t) {
            McmtfgMod.LOGGER.error("MC-MTFG: Exception in vkQueueSubmit override; falling back to vkQueueSubmit2KHR", t);
        }
    }
}
