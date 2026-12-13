package io.github.mcmtfg.gpu;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import io.github.mcmtfg.McmtfgMod;
import io.github.mcmtfg.config.McmtfgConfig;
import io.github.mcmtfg.motion.MotionStateTracker;
import io.github.mcmtfg.npu.FgMtkNpuBridge;
import it.unimi.dsi.fastutil.longs.LongList;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkOffset3D;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;

/**
 * Milestone 3A Live 2x Frame Generation pipeline.
 * 1) onPreSwapchainBlit: records a Y-flipped blit from RenderPearl's scene VkImage into histImages[currSlot]
 *    on RenderPearl's own command encoder stream (so it runs strictly after s0 finishes rendering).
 * 2) onPresent (after encoder.submit()): waits on submitSemaphore via vkWaitSemaphores, runs
 *    fg_pack_low.comp -> MDLA 5.0 RIFE -> fg_warp_blend.comp, presents the interpolated frame,
 *    acquires the next swapchain image, and presents the real frame.
 */
public final class McmtfgFramePipeline {
    private static final McmtfgFramePipeline INSTANCE = new McmtfgFramePipeline();

    private volatile long lastVkImage = 0L;
    private volatile long lastVkImageView = 0L;
    private volatile int srcWidth = 0;
    private volatile int srcHeight = 0;
    private volatile int swapWidth = 0;
    private volatile int swapHeight = 0;

    private long fpsWindowStartNs = 0L;
    private int fpsWindowFrames = 0;
    private int fpsWindowGenFrames = 0;
    private volatile float measuredFps = 0.0f;
    private volatile float outputFps = 0.0f;
    private volatile long totalBlits = 0L;
    private volatile long generatedFrames = 0L;
    private volatile float lastNpuMs = 0.0f;
    private volatile int maliTimeoutRecoveries = 0;

    // Zero-copy AHB <-> Vulkan <-> MDLA slot 0
    private volatile boolean zeroCopyProbed = false;
    private volatile boolean zeroCopyReady = false;
    private long[] slot0Low = null;  // [ahbPtr, vkBuf, vkMem, allocSize]
    private long[] slot0Flow = null; // [ahbPtr, vkBuf, vkMem, allocSize]

    // Fallback 64B zero buffer so warp descriptor binding 2 is always valid even without NPU
    private long dummyFlowBuf = 0L;
    private long dummyFlowMem = 0L;

    // Compute pipeline resources
    private boolean computeInitAttempted = false;
    private boolean computeReady = false;
    private long fgCmdPool = 0L;
    private VkCommandBuffer fgCmdBuf = null;
    private long fgFence = 0L;
    private long linearSampler = 0L;
    private long descPool = 0L;

    private long packSetLayout = 0L;
    private long packPipeLayout = 0L;
    private long packPipeline = 0L;
    private final long[] packDescSets = new long[2];

    private long warpSetLayout = 0L;
    private long warpPipeLayout = 0L;
    private long warpPipeline = 0L;
    private final long[] warpDescSets = new long[2];

    // Right-side-up ping-pong history + interpolated output images (RGBA8)
    private int allocW = 0;
    private int allocH = 0;
    private final long[] histImages = new long[2];
    private final long[] histMems = new long[2];
    private final long[] histViews = new long[2];
    private long interpImage = 0L;
    private long interpMem = 0L;
    private long interpView = 0L;

    private int currSlot = 0;
    private boolean hasPrevFrame = false;
    private boolean pendingFgPresent = false;
    private int pendingSlot = 0;
    private int pendingW = 0;
    private int pendingH = 0;
    private int pendingSwapW = 0;
    private int pendingSwapH = 0;
    private VulkanCommandEncoder pendingEncoder = null;
    private boolean loggedLiveFgActive = false;

    // Cached reflection handles
    private static volatile boolean reflectDone = false;
    private static volatile boolean reflectOk = false;
    private static Field fSwapchain;
    private static Field fSwapchainImages;
    private static Field fAcquireSems;
    private static Field fCurrAcquireSem;
    private static Field fPresentSems;
    private static Field fCurrImageIdx;
    private static Field fPresentQueue;
    private static Field fSwapchainSuboptimal;
    private static Field fSwapchainOutOfDate;
    private static Field fSubmitSemaphore;
    private static Field fCurrentSubmitIndex;
    private static Method mAllocTransientCb;
    private static Method mExecuteCb;

    private McmtfgFramePipeline() {}

    public static McmtfgFramePipeline get() {
        return INSTANCE;
    }

    /**
     * Called at VulkanGpuSurface.blitFromTexture() HEAD.
     * Returns true if MC-MTFG intercepted the blit for live FG (caller should cancel stock blit).
     */
    public boolean onPreSwapchainBlit(
        VulkanGpuSurface surface,
        VulkanDevice device,
        VulkanCommandEncoder encoder,
        long vkImage,
        long vkImageView,
        int width,
        int height,
        int swapW,
        int swapH
    ) {
        totalBlits++;
        pendingFgPresent = false;
        boolean changed = (vkImage != lastVkImage || width != srcWidth || height != srcHeight || swapW != swapWidth || swapH != swapHeight);
        lastVkImage = vkImage;
        lastVkImageView = vkImageView;
        srcWidth = width;
        srcHeight = height;
        swapWidth = swapW;
        swapHeight = swapH;

        McmtfgConfig cfg = McmtfgConfig.get();
        if (changed && vkImage != 0L) {
            McmtfgMod.LOGGER.info(
                "MC-MTFG: Live frame hook active | vkImage=0x{} | src={}x{} -> swap={}x{} | AHB={} | FG={} ({})",
                Long.toHexString(vkImage), width, height, swapW, swapH,
                VulkanProfileCaps.canZeroCopyAhb(),
                cfg.fgMode, cfg.fgMultiplier
            );
        }

        if (!zeroCopyProbed && device != null && VulkanProfileCaps.canZeroCopyAhb() && FgMtkNpuBridge.isNpuReady()) {
            zeroCopyProbed = true;
            initZeroCopyBridge(device);
        }

        updateFpsCounter();

        boolean wantFg = (cfg.fgMode != McmtfgConfig.FgMode.OFF)
            && device != null && surface != null && encoder != null
            && vkImage != 0L && width > 0 && height > 0 && swapW > 0 && swapH > 0;

        if (!wantFg) {
            hasPrevFrame = false;
            return false;
        }

        return recordHistoryCaptureOnEncoder(surface, device, encoder, vkImage, width, height, swapW, swapH);
    }

    private boolean recordHistoryCaptureOnEncoder(
        VulkanGpuSurface surface,
        VulkanDevice device,
        VulkanCommandEncoder encoder,
        long srcVkImage,
        int w,
        int h,
        int swapW,
        int swapH
    ) {
        ensureReflection();
        if (!reflectOk) {
            return false;
        }

        try {
            if (fSwapchainOutOfDate.getBoolean(surface) || fCurrImageIdx.getInt(surface) < 0) {
                return false;
            }

            VkDevice vkDev = device.vkDevice();
            if (!computeInitAttempted) {
                computeInitAttempted = true;
                computeReady = initComputePipelines(device);
            }
            if (!computeReady) {
                return false;
            }
            if (w != allocW || h != allocH) {
                // Only safe to recreate images when our own compute queue is idle
                if (fgFence != 0L) {
                    VK10.vkWaitForFences(vkDev, fgFence, true, 1_000_000_000L);
                }
                if (!recreateFrameImages(vkDev, w, h)) {
                    return false;
                }
            }

            VkCommandBuffer cb = (VkCommandBuffer) mAllocTransientCb.invoke(encoder);
            if (cb == null) {
                return false;
            }

            int slot = currSlot;
            long dstHist = histImages[slot];

            try (MemoryStack stack = MemoryStack.stackPush()) {
                // Barrier: wait for s0 scene writes on srcVkImage (stays GENERAL), transition dstHist -> TRANSFER_DST
                VkImageMemoryBarrier.Buffer bPre = VkImageMemoryBarrier.calloc(2, stack);
                bPre.get(0).sType$Default()
                    .srcAccessMask(VK10.VK_ACCESS_MEMORY_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                    .newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(srcVkImage);
                bPre.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);

                bPre.get(1).sType$Default()
                    .srcAccessMask(0)
                    .dstAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                    .newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(dstHist);
                bPre.get(1).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);

                VK10.vkCmdPipelineBarrier(
                    cb,
                    VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0, null, null, bPre
                );

                // Y-flipped blit into histImages[slot] so history is right-side-up RGBA8
                VkOffset3D.Buffer srcOff = VkOffset3D.calloc(2, stack);
                srcOff.get(0).set(0, 0, 0);
                srcOff.get(1).set(w, h, 1);
                VkOffset3D.Buffer dstOff = VkOffset3D.calloc(2, stack);
                dstOff.get(0).set(0, h, 0);
                dstOff.get(1).set(w, 0, 1);

                VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
                blit.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                blit.get(0).srcOffsets(srcOff);
                blit.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                blit.get(0).dstOffsets(dstOff);

                VK10.vkCmdBlitImage(
                    cb,
                    srcVkImage, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    dstHist, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    blit, VK10.VK_FILTER_NEAREST
                );

                // Transition dstHist -> SHADER_READ_ONLY_OPTIMAL for pack + warp compute shaders
                VkImageMemoryBarrier.Buffer bPost = VkImageMemoryBarrier.calloc(1, stack);
                bPost.get(0).sType$Default()
                    .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_TRANSFER_READ_BIT)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .newLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(dstHist);
                bPost.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);

                VK10.vkCmdPipelineBarrier(
                    cb,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0, null, null, bPost
                );
            }

            int endRes = VK10.vkEndCommandBuffer(cb);
            if (endRes != VK10.VK_SUCCESS) {
                McmtfgMod.LOGGER.warn("MC-MTFG: vkEndCommandBuffer failed on history capture (res={})", endRes);
                return false;
            }
            mExecuteCb.invoke(encoder, cb);

            pendingFgPresent = true;
            pendingSlot = slot;
            pendingW = w;
            pendingH = h;
            pendingSwapW = swapW;
            pendingSwapH = swapH;
            pendingEncoder = encoder;
            return true;
        } catch (Throwable t) {
            McmtfgMod.LOGGER.error("MC-MTFG: History capture error (falling back to native blit)", t);
            pendingFgPresent = false;
            hasPrevFrame = false;
            return false;
        }
    }

    /**
     * Called at VulkanGpuSurface.present() HEAD (immediately after encoder.submit()).
     * Returns true if MC-MTFG handled presentation (caller should cancel stock present).
     */
    public boolean onPresent(VulkanGpuSurface surface, VulkanDevice device) {
        if (!pendingFgPresent) {
            return false;
        }
        pendingFgPresent = false;

        VulkanCommandEncoder enc = pendingEncoder;
        pendingEncoder = null;
        if (surface == null || device == null || enc == null || !reflectOk) {
            hasPrevFrame = false;
            return false;
        }

        int cIdx = pendingSlot;
        int w = pendingW;
        int h = pendingH;
        int swapW = pendingSwapW;
        int swapH = pendingSwapH;
        McmtfgConfig cfg = McmtfgConfig.get();

        try {
            VkDevice vkDev = device.vkDevice();
            VkQueue gfxQueue = device.graphicsQueue().vkQueue();

            // 1. Wait thread-safely for RenderPearl's just-submitted Frame N + history blit via timeline semaphore
            if (!waitForLatestSubmit(vkDev, enc)) {
                McmtfgMod.LOGGER.warn("MC-MTFG: Timeline wait timed out before FG present");
                hasPrevFrame = false;
                fCurrImageIdx.setInt(surface, -1);
                return true;
            }

            long swapchain = fSwapchain.getLong(surface);
            LongList swapImages = (LongList) fSwapchainImages.get(surface);
            long[] acquireSems = (long[]) fAcquireSems.get(surface);
            int currAcqIdx = fCurrAcquireSem.getInt(surface);
            long[] presentSems = (long[]) fPresentSems.get(surface);
            int currImgIdx = fCurrImageIdx.getInt(surface);
            VkQueue presentQueue = (VkQueue) fPresentQueue.get(surface);

            if (swapchain == 0L || currImgIdx < 0 || currImgIdx >= swapImages.size()) {
                hasPrevFrame = false;
                return true;
            }

            // First frame after enabling FG or resizing: present real frame once to seed history
            if (!hasPrevFrame) {
                presentImageToSwapchain(
                    vkDev, gfxQueue, presentQueue, swapchain,
                    histImages[cIdx], VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, true,
                    swapImages.getLong(currImgIdx), currImgIdx,
                    acquireSems[currAcqIdx], presentSems[currImgIdx],
                    w, h, swapW, swapH, surface
                );
                fCurrImageIdx.setInt(surface, -1);
                hasPrevFrame = true;
                currSlot = 1 - cIdx;
                return true;
            }

            boolean useNpu = (cfg.fgMode == McmtfgConfig.FgMode.AUTO_NPU) && zeroCopyReady;
            boolean cameraCut = MotionStateTracker.get().isCameraCut();
            float npuMs = 0.0f;

            if (useNpu && !cameraCut) {
                if (dispatchPack(vkDev, gfxQueue, cIdx)) {
                    npuMs = FgMtkNpuBridge.runSlot(0);
                    if (npuMs >= 0.0f) {
                        lastNpuMs = npuMs;
                    } else {
                        McmtfgMod.LOGGER.warn("MC-MTFG: MDLA runSlot(0) failed ({}), using camera-cut passthrough", npuMs);
                        cameraCut = true;
                    }
                } else {
                    cameraCut = true;
                }
            } else if (!useNpu) {
                cameraCut = true;
            }

            // 2. Synthesize interp(N-1, N) into interpImage and present on swapImg_0
            boolean interpOk = dispatchWarpAndPresent(
                vkDev, gfxQueue, presentQueue, swapchain,
                cIdx, swapImages.getLong(currImgIdx), currImgIdx,
                acquireSems[currAcqIdx], presentSems[currImgIdx],
                w, h, swapW, swapH, cameraCut, cfg, surface
            );

            if (interpOk) {
                generatedFrames++;
                fpsWindowGenFrames++;
                if (!loggedLiveFgActive) {
                    loggedLiveFgActive = true;
                    McmtfgMod.LOGGER.info(
                        "MC-MTFG: LIVE 2x FRAME GENERATION ACTIVE | mode={} | npu={} | mdla={}ms | {}x{}",
                        cfg.fgMode, useNpu, String.format(java.util.Locale.ROOT, "%.2f", npuMs), w, h
                    );
                }

                // 3. Acquire swapImg_1 and present real Frame N from histImages[cIdx]
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    int nextAcqIdx = (currAcqIdx + 1) % acquireSems.length;
                    fCurrAcquireSem.setInt(surface, nextAcqIdx);
                    IntBuffer pNextIdx = stack.mallocInt(1);
                    int acqRes = KHRSwapchain.vkAcquireNextImageKHR(
                        vkDev, swapchain, 2_000_000_000L, acquireSems[nextAcqIdx], VK10.VK_NULL_HANDLE, pNextIdx
                    );
                    if (acqRes == VK10.VK_SUCCESS || acqRes == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                        if (acqRes == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                            fSwapchainSuboptimal.setBoolean(surface, true);
                        }
                        int nextImgIdx = pNextIdx.get(0);
                        presentImageToSwapchain(
                            vkDev, gfxQueue, presentQueue, swapchain,
                            histImages[cIdx], VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, true,
                            swapImages.getLong(nextImgIdx), nextImgIdx,
                            acquireSems[nextAcqIdx], presentSems[nextImgIdx],
                            w, h, swapW, swapH, surface
                        );
                    } else if (acqRes == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
                        fSwapchainSuboptimal.setBoolean(surface, true);
                        fSwapchainOutOfDate.setBoolean(surface, true);
                    }
                }
            } else {
                // Interp failed: still present the real frame on swapImg_0
                presentImageToSwapchain(
                    vkDev, gfxQueue, presentQueue, swapchain,
                    histImages[cIdx], VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, true,
                    swapImages.getLong(currImgIdx), currImgIdx,
                    acquireSems[currAcqIdx], presentSems[currImgIdx],
                    w, h, swapW, swapH, surface
                );
            }

            fCurrImageIdx.setInt(surface, -1);
            currSlot = 1 - cIdx;
            return true;
        } catch (Throwable t) {
            McmtfgMod.LOGGER.error("MC-MTFG: Live FG present error", t);
            hasPrevFrame = false;
            try { fCurrImageIdx.setInt(surface, -1); } catch (Throwable ignored) {}
            return true;
        }
    }

    private boolean waitForLatestSubmit(VkDevice vkDev, VulkanCommandEncoder enc) {
        try {
            long sem = fSubmitSemaphore.getLong(enc);
            long target = fCurrentSubmitIndex.getLong(enc) - 1L;
            if (sem == 0L || target <= 0L) {
                return true;
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkSemaphoreWaitInfo wi = VkSemaphoreWaitInfo.calloc(stack)
                    .sType$Default()
                    .semaphoreCount(1)
                    .pSemaphores(stack.longs(sem))
                    .pValues(stack.longs(target));
                int res = VK12.vkWaitSemaphores(vkDev, wi, 2_000_000_000L);
                return res == VK10.VK_SUCCESS;
            }
        } catch (Throwable t) {
            McmtfgMod.LOGGER.warn("MC-MTFG: waitForLatestSubmit failed: {}", t.toString());
            return false;
        }
    }

    private boolean dispatchPack(VkDevice vkDev, VkQueue queue, int cIdx) {
        int lowW = FgMtkNpuBridge.getLowW();
        int lowH = FgMtkNpuBridge.getLowH();
        if (lowW <= 0 || lowH <= 0 || slot0Low == null) return false;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK10.vkResetFences(vkDev, fgFence);
            VK10.vkResetCommandBuffer(fgCmdBuf, 0);
            VkCommandBufferBeginInfo bi = VkCommandBufferBeginInfo.calloc(stack)
                .sType$Default()
                .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            VK10.vkBeginCommandBuffer(fgCmdBuf, bi);

            VK10.vkCmdBindPipeline(fgCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, packPipeline);
            VK10.vkCmdBindDescriptorSets(
                fgCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, packPipeLayout,
                0, stack.longs(packDescSets[cIdx]), null
            );

            ByteBuffer pc = stack.malloc(16);
            pc.putInt(0, lowW);
            pc.putInt(4, lowH);
            pc.putFloat(8, 0.5f);
            pc.putInt(12, 0); // flipY=0 (histImages are already right-side-up)
            VK10.vkCmdPushConstants(fgCmdBuf, packPipeLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);

            VK10.vkCmdDispatch(fgCmdBuf, (lowW + 15) / 16, (lowH + 15) / 16, 1);

            VkBufferMemoryBarrier.Buffer bOut = VkBufferMemoryBarrier.calloc(1, stack);
            bOut.get(0).sType$Default()
                .srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_HOST_READ_BIT | VK10.VK_ACCESS_MEMORY_READ_BIT)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .buffer(slot0Low[1])
                .offset(0)
                .size(slot0Low[3]);
            VK10.vkCmdPipelineBarrier(
                fgCmdBuf,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_HOST_BIT | VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                0, null, bOut, null
            );

            VK10.vkEndCommandBuffer(fgCmdBuf);
            return submitAndWaitFence(vkDev, queue);
        }
    }

    private boolean dispatchWarpAndPresent(
        VkDevice vkDev,
        VkQueue gfxQueue,
        VkQueue presentQueue,
        long swapchain,
        int cIdx,
        long swapImg,
        int swapImgIdx,
        long acqSem,
        long presSem,
        int w,
        int h,
        int swapW,
        int swapH,
        boolean cameraCut,
        McmtfgConfig cfg,
        VulkanGpuSurface surface
    ) {
        int flowW = Math.max(1, FgMtkNpuBridge.getFlowW());
        int flowH = Math.max(1, FgMtkNpuBridge.getFlowH());

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK10.vkResetFences(vkDev, fgFence);
            VK10.vkResetCommandBuffer(fgCmdBuf, 0);
            VkCommandBufferBeginInfo bi = VkCommandBufferBeginInfo.calloc(stack)
                .sType$Default()
                .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            VK10.vkBeginCommandBuffer(fgCmdBuf, bi);

            // Transition interpImage -> GENERAL for compute imageStore
            VkImageMemoryBarrier.Buffer bInterp = VkImageMemoryBarrier.calloc(1, stack);
            bInterp.get(0).sType$Default()
                .srcAccessMask(0)
                .dstAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                .newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(interpImage);
            bInterp.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            VK10.vkCmdPipelineBarrier(
                fgCmdBuf,
                VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                0, null, null, bInterp
            );

            VK10.vkCmdBindPipeline(fgCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpPipeline);
            VK10.vkCmdBindDescriptorSets(
                fgCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpPipeLayout,
                0, stack.longs(warpDescSets[cIdx]), null
            );

            int flags = (cameraCut ? 1 : 0) | (cfg.splitScreenDebug ? 2 : 0); // flipY=0
            ByteBuffer pc = stack.malloc(32);
            pc.putInt(0, w);
            pc.putInt(4, h);
            pc.putInt(8, flowW);
            pc.putInt(12, flowH);
            pc.putFloat(16, 1.0f);
            pc.putFloat(20, cfg.sharpness);
            pc.putInt(24, flags);
            pc.putInt(28, 0);
            VK10.vkCmdPushConstants(fgCmdBuf, warpPipeLayout, VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);

            VK10.vkCmdDispatch(fgCmdBuf, (w + 15) / 16, (h + 15) / 16, 1);

            // Transition interpImage -> TRANSFER_SRC and swapImg -> TRANSFER_DST
            VkImageMemoryBarrier.Buffer bBlit = VkImageMemoryBarrier.calloc(2, stack);
            bBlit.get(0).sType$Default()
                .srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                .newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(interpImage);
            bBlit.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);

            bBlit.get(1).sType$Default()
                .srcAccessMask(0)
                .dstAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                .newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(swapImg);
            bBlit.get(1).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);

            VK10.vkCmdPipelineBarrier(
                fgCmdBuf,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, null, null, bBlit
            );

            // Straight right-side-up blit interpImage -> swapImg
            int bw = Math.min(swapW, w);
            int bh = Math.min(swapH, h);
            VkOffset3D.Buffer srcOff = VkOffset3D.calloc(2, stack);
            srcOff.get(0).set(0, 0, 0);
            srcOff.get(1).set(bw, bh, 1);
            VkOffset3D.Buffer dstOff = VkOffset3D.calloc(2, stack);
            dstOff.get(0).set(0, 0, 0);
            dstOff.get(1).set(bw, bh, 1);

            VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
            blit.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            blit.get(0).srcOffsets(srcOff);
            blit.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            blit.get(0).dstOffsets(dstOff);

            VK10.vkCmdBlitImage(
                fgCmdBuf,
                interpImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                swapImg, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                blit, VK10.VK_FILTER_NEAREST
            );

            // Transition swapImg -> PRESENT_SRC_KHR
            VkImageMemoryBarrier.Buffer bPres = VkImageMemoryBarrier.calloc(1, stack);
            bPres.get(0).sType$Default()
                .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(0)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .newLayout(KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(swapImg);
            bPres.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);

            VK10.vkCmdPipelineBarrier(
                fgCmdBuf,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                0, null, null, bPres
            );

            VK10.vkEndCommandBuffer(fgCmdBuf);

            VkSubmitInfo si = VkSubmitInfo.calloc(stack)
                .sType$Default()
                .waitSemaphoreCount(1)
                .pWaitSemaphores(stack.longs(acqSem))
                .pWaitDstStageMask(stack.ints(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT))
                .pCommandBuffers(stack.pointers(fgCmdBuf))
                .pSignalSemaphores(stack.longs(presSem));

            if (VK10.vkQueueSubmit(gfxQueue, si, fgFence) != VK10.VK_SUCCESS) {
                return false;
            }
            if (VK10.vkWaitForFences(vkDev, fgFence, true, 2_000_000_000L) != VK10.VK_SUCCESS) {
                return false;
            }

            return queuePresentSafe(presentQueue, swapchain, swapImgIdx, presSem, surface, stack);
        }
    }

    private boolean presentImageToSwapchain(
        VkDevice vkDev,
        VkQueue gfxQueue,
        VkQueue presentQueue,
        long swapchain,
        long srcImg,
        int srcOldLayout,
        boolean restoreShaderReadOnly,
        long swapImg,
        int swapImgIdx,
        long acqSem,
        long presSem,
        int w,
        int h,
        int swapW,
        int swapH,
        VulkanGpuSurface surface
    ) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK10.vkResetFences(vkDev, fgFence);
            VK10.vkResetCommandBuffer(fgCmdBuf, 0);
            VkCommandBufferBeginInfo bi = VkCommandBufferBeginInfo.calloc(stack)
                .sType$Default()
                .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            VK10.vkBeginCommandBuffer(fgCmdBuf, bi);

            VkImageMemoryBarrier.Buffer bPre = VkImageMemoryBarrier.calloc(2, stack);
            bPre.get(0).sType$Default()
                .srcAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT)
                .dstAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
                .oldLayout(srcOldLayout)
                .newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(srcImg);
            bPre.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);

            bPre.get(1).sType$Default()
                .srcAccessMask(0)
                .dstAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                .newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(swapImg);
            bPre.get(1).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);

            VK10.vkCmdPipelineBarrier(
                fgCmdBuf,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, null, null, bPre
            );

            int bw = Math.min(swapW, w);
            int bh = Math.min(swapH, h);
            VkOffset3D.Buffer srcOff = VkOffset3D.calloc(2, stack);
            srcOff.get(0).set(0, 0, 0);
            srcOff.get(1).set(bw, bh, 1);
            VkOffset3D.Buffer dstOff = VkOffset3D.calloc(2, stack);
            dstOff.get(0).set(0, 0, 0);
            dstOff.get(1).set(bw, bh, 1);

            VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
            blit.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            blit.get(0).srcOffsets(srcOff);
            blit.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            blit.get(0).dstOffsets(dstOff);

            VK10.vkCmdBlitImage(
                fgCmdBuf,
                srcImg, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                swapImg, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                blit, VK10.VK_FILTER_NEAREST
            );

            int postCount = restoreShaderReadOnly ? 2 : 1;
            VkImageMemoryBarrier.Buffer bPost = VkImageMemoryBarrier.calloc(postCount, stack);
            bPost.get(0).sType$Default()
                .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(0)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .newLayout(KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(swapImg);
            bPost.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);

            if (restoreShaderReadOnly) {
                bPost.get(1).sType$Default()
                    .srcAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                    .newLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(srcImg);
                bPost.get(1).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            }

            VK10.vkCmdPipelineBarrier(
                fgCmdBuf,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                0, null, null, bPost
            );

            VK10.vkEndCommandBuffer(fgCmdBuf);

            VkSubmitInfo si = VkSubmitInfo.calloc(stack)
                .sType$Default()
                .waitSemaphoreCount(1)
                .pWaitSemaphores(stack.longs(acqSem))
                .pWaitDstStageMask(stack.ints(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT))
                .pCommandBuffers(stack.pointers(fgCmdBuf))
                .pSignalSemaphores(stack.longs(presSem));

            if (VK10.vkQueueSubmit(gfxQueue, si, fgFence) != VK10.VK_SUCCESS) {
                return false;
            }
            if (VK10.vkWaitForFences(vkDev, fgFence, true, 2_000_000_000L) != VK10.VK_SUCCESS) {
                return false;
            }

            return queuePresentSafe(presentQueue, swapchain, swapImgIdx, presSem, surface, stack);
        }
    }

    private boolean queuePresentSafe(
        VkQueue presentQueue,
        long swapchain,
        int imgIdx,
        long waitSem,
        VulkanGpuSurface surface,
        MemoryStack stack
    ) {
        VkPresentInfoKHR pi = VkPresentInfoKHR.calloc(stack)
            .sType$Default()
            .pWaitSemaphores(stack.longs(waitSem))
            .swapchainCount(1)
            .pSwapchains(stack.longs(swapchain))
            .pImageIndices(stack.ints(imgIdx));
        int res = KHRSwapchain.vkQueuePresentKHR(presentQueue, pi);
        if (res == VK10.VK_SUCCESS) {
            return true;
        }
        try {
            if (res == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                fSwapchainSuboptimal.setBoolean(surface, true);
                return true;
            }
            if (res == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR || res == KHRSurface.VK_ERROR_SURFACE_LOST_KHR) {
                fSwapchainSuboptimal.setBoolean(surface, true);
                fSwapchainOutOfDate.setBoolean(surface, true);
                return false;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private boolean submitAndWaitFence(VkDevice vkDev, VkQueue queue) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSubmitInfo si = VkSubmitInfo.calloc(stack)
                .sType$Default()
                .pCommandBuffers(stack.pointers(fgCmdBuf));
            if (VK10.vkQueueSubmit(queue, si, fgFence) != VK10.VK_SUCCESS) return false;
            return VK10.vkWaitForFences(vkDev, fgFence, true, 2_000_000_000L) == VK10.VK_SUCCESS;
        }
    }

    private boolean initComputePipelines(VulkanDevice device) {
        try {
            byte[] packBytes = readResourceBytes("/assets/mcmtfg/shaders/fg_pack_low.comp.spv");
            byte[] warpBytes = readResourceBytes("/assets/mcmtfg/shaders/fg_warp_blend.comp.spv");
            if (packBytes == null || warpBytes == null) {
                McmtfgMod.LOGGER.warn("MC-MTFG: Missing SPIR-V compute shaders in JAR");
                return false;
            }

            VkDevice vkDev = device.vkDevice();
            int gfxFamily = device.graphicsQueue().queueFamilyIndex();

            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkCommandPoolCreateInfo cpInfo = VkCommandPoolCreateInfo.calloc(stack)
                    .sType$Default()
                    .flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                    .queueFamilyIndex(gfxFamily);
                LongBuffer pPool = stack.mallocLong(1);
                if (VK10.vkCreateCommandPool(vkDev, cpInfo, null, pPool) != VK10.VK_SUCCESS) return false;
                fgCmdPool = pPool.get(0);

                VkCommandBufferAllocateInfo cbInfo = VkCommandBufferAllocateInfo.calloc(stack)
                    .sType$Default()
                    .commandPool(fgCmdPool)
                    .level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                    .commandBufferCount(1);
                PointerBuffer pCb = stack.mallocPointer(1);
                if (VK10.vkAllocateCommandBuffers(vkDev, cbInfo, pCb) != VK10.VK_SUCCESS) return false;
                fgCmdBuf = new VkCommandBuffer(pCb.get(0), vkDev);

                VkFenceCreateInfo fInfo = VkFenceCreateInfo.calloc(stack)
                    .sType$Default()
                    .flags(VK10.VK_FENCE_CREATE_SIGNALED_BIT);
                LongBuffer pFence = stack.mallocLong(1);
                if (VK10.vkCreateFence(vkDev, fInfo, null, pFence) != VK10.VK_SUCCESS) return false;
                fgFence = pFence.get(0);

                VkSamplerCreateInfo sampInfo = VkSamplerCreateInfo.calloc(stack)
                    .sType$Default()
                    .magFilter(VK10.VK_FILTER_LINEAR)
                    .minFilter(VK10.VK_FILTER_LINEAR)
                    .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
                LongBuffer pSamp = stack.mallocLong(1);
                if (VK10.vkCreateSampler(vkDev, sampInfo, null, pSamp) != VK10.VK_SUCCESS) return false;
                linearSampler = pSamp.get(0);

                // Tiny dummy storage buffer fallback when NPU is unavailable
                long[] dummy = createDummyStorageBuffer(vkDev, stack, 64);
                if (dummy != null) {
                    dummyFlowBuf = dummy[0];
                    dummyFlowMem = dummy[1];
                }

                VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(3, stack);
                poolSizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(8);
                poolSizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(4);
                poolSizes.get(2).type(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(2);

                VkDescriptorPoolCreateInfo dpInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType$Default()
                    .maxSets(4)
                    .pPoolSizes(poolSizes);
                LongBuffer pDp = stack.mallocLong(1);
                if (VK10.vkCreateDescriptorPool(vkDev, dpInfo, null, pDp) != VK10.VK_SUCCESS) return false;
                descPool = pDp.get(0);

                VkDescriptorSetLayoutBinding.Buffer packBindings = VkDescriptorSetLayoutBinding.calloc(3, stack);
                packBindings.get(0).binding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
                packBindings.get(1).binding(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
                packBindings.get(2).binding(2).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);

                VkDescriptorSetLayoutCreateInfo packDsl = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default().pBindings(packBindings);
                LongBuffer pDsl = stack.mallocLong(1);
                if (VK10.vkCreateDescriptorSetLayout(vkDev, packDsl, null, pDsl) != VK10.VK_SUCCESS) return false;
                packSetLayout = pDsl.get(0);

                VkDescriptorSetLayoutBinding.Buffer warpBindings = VkDescriptorSetLayoutBinding.calloc(4, stack);
                warpBindings.get(0).binding(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
                warpBindings.get(1).binding(1).descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
                warpBindings.get(2).binding(2).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);
                warpBindings.get(3).binding(3).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT);

                VkDescriptorSetLayoutCreateInfo warpDsl = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default().pBindings(warpBindings);
                if (VK10.vkCreateDescriptorSetLayout(vkDev, warpDsl, null, pDsl) != VK10.VK_SUCCESS) return false;
                warpSetLayout = pDsl.get(0);

                VkDescriptorSetAllocateInfo dsAlloc = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType$Default()
                    .descriptorPool(descPool)
                    .pSetLayouts(stack.longs(packSetLayout, packSetLayout, warpSetLayout, warpSetLayout));
                LongBuffer pSets = stack.mallocLong(4);
                if (VK10.vkAllocateDescriptorSets(vkDev, dsAlloc, pSets) != VK10.VK_SUCCESS) return false;
                packDescSets[0] = pSets.get(0);
                packDescSets[1] = pSets.get(1);
                warpDescSets[0] = pSets.get(2);
                warpDescSets[1] = pSets.get(3);

                packPipeLayout = createPipelineLayout(vkDev, stack, packSetLayout, 16);
                warpPipeLayout = createPipelineLayout(vkDev, stack, warpSetLayout, 32);
                if (packPipeLayout == 0L || warpPipeLayout == 0L) return false;

                long packMod = createShaderModule(vkDev, stack, packBytes);
                long warpMod = createShaderModule(vkDev, stack, warpBytes);
                if (packMod == 0L || warpMod == 0L) return false;

                packPipeline = createComputePipeline(vkDev, stack, packMod, packPipeLayout);
                warpPipeline = createComputePipeline(vkDev, stack, warpMod, warpPipeLayout);
                VK10.vkDestroyShaderModule(vkDev, packMod, null);
                VK10.vkDestroyShaderModule(vkDev, warpMod, null);

                if (packPipeline == 0L || warpPipeline == 0L) return false;
                McmtfgMod.LOGGER.info("MC-MTFG: Compute FG pipelines compiled successfully on {}", VulkanProfileCaps.getDeviceName());
                return true;
            }
        } catch (Throwable t) {
            McmtfgMod.LOGGER.error("MC-MTFG: Failed to initialize FG compute pipelines", t);
            return false;
        }
    }

    private boolean recreateFrameImages(VkDevice vkDev, int w, int h) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            for (int i = 0; i < 2; i++) {
                if (histViews[i] != 0L) { VK10.vkDestroyImageView(vkDev, histViews[i], null); histViews[i] = 0L; }
                if (histImages[i] != 0L) { VK10.vkDestroyImage(vkDev, histImages[i], null); histImages[i] = 0L; }
                if (histMems[i] != 0L) { VK10.vkFreeMemory(vkDev, histMems[i], null); histMems[i] = 0L; }
            }
            if (interpView != 0L) { VK10.vkDestroyImageView(vkDev, interpView, null); interpView = 0L; }
            if (interpImage != 0L) { VK10.vkDestroyImage(vkDev, interpImage, null); interpImage = 0L; }
            if (interpMem != 0L) { VK10.vkFreeMemory(vkDev, interpMem, null); interpMem = 0L; }

            int histUsage = VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT
                | VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
            long[] h0 = createRgba8Image(vkDev, stack, w, h, histUsage);
            long[] h1 = createRgba8Image(vkDev, stack, w, h, histUsage);
            long[] out = createRgba8Image(vkDev, stack, w, h,
                VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT);

            if (h0 == null || h1 == null || out == null) return false;

            histImages[0] = h0[0]; histMems[0] = h0[1]; histViews[0] = h0[2];
            histImages[1] = h1[0]; histMems[1] = h1[1]; histViews[1] = h1[2];
            interpImage = out[0]; interpMem = out[1]; interpView = out[2];

            long flowBuf = (slot0Flow != null) ? slot0Flow[1] : dummyFlowBuf;
            long flowRange = (slot0Flow != null) ? slot0Flow[3] : 64L;

            for (int cIdx = 0; cIdx < 2; cIdx++) {
                int pIdx = 1 - cIdx;
                if (slot0Low != null) {
                    VkDescriptorImageInfo.Buffer img0 = VkDescriptorImageInfo.calloc(1, stack)
                        .sampler(linearSampler).imageView(histViews[pIdx]).imageLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                    VkDescriptorImageInfo.Buffer img1 = VkDescriptorImageInfo.calloc(1, stack)
                        .sampler(linearSampler).imageView(histViews[cIdx]).imageLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                    VkDescriptorBufferInfo.Buffer bufLow = VkDescriptorBufferInfo.calloc(1, stack)
                        .buffer(slot0Low[1]).offset(0).range(slot0Low[3]);

                    VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(3, stack);
                    writes.get(0).sType$Default().dstSet(packDescSets[cIdx]).dstBinding(0).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(img0);
                    writes.get(1).sType$Default().dstSet(packDescSets[cIdx]).dstBinding(1).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(img1);
                    writes.get(2).sType$Default().dstSet(packDescSets[cIdx]).dstBinding(2).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(bufLow);
                    VK10.vkUpdateDescriptorSets(vkDev, writes, null);
                }

                if (flowBuf != 0L) {
                    VkDescriptorImageInfo.Buffer wImg0 = VkDescriptorImageInfo.calloc(1, stack)
                        .sampler(linearSampler).imageView(histViews[pIdx]).imageLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                    VkDescriptorImageInfo.Buffer wImg1 = VkDescriptorImageInfo.calloc(1, stack)
                        .sampler(linearSampler).imageView(histViews[cIdx]).imageLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                    VkDescriptorBufferInfo.Buffer wFlow = VkDescriptorBufferInfo.calloc(1, stack)
                        .buffer(flowBuf).offset(0).range(flowRange);
                    VkDescriptorImageInfo.Buffer wOut = VkDescriptorImageInfo.calloc(1, stack)
                        .imageView(interpView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

                    VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(4, stack);
                    writes.get(0).sType$Default().dstSet(warpDescSets[cIdx]).dstBinding(0).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(wImg0);
                    writes.get(1).sType$Default().dstSet(warpDescSets[cIdx]).dstBinding(1).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(wImg1);
                    writes.get(2).sType$Default().dstSet(warpDescSets[cIdx]).dstBinding(2).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(wFlow);
                    writes.get(3).sType$Default().dstSet(warpDescSets[cIdx]).dstBinding(3).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).pImageInfo(wOut);
                    VK10.vkUpdateDescriptorSets(vkDev, writes, null);
                }
            }

            allocW = w;
            allocH = h;
            hasPrevFrame = false;
            currSlot = 0;
            McmtfgMod.LOGGER.info("MC-MTFG: Allocated FG history & interp images ({}x{})", w, h);
            return true;
        }
    }

    private static long[] createDummyStorageBuffer(VkDevice vkDev, MemoryStack stack, int bytes) {
        VkBufferCreateInfo bInfo = VkBufferCreateInfo.calloc(stack)
            .sType$Default()
            .size(bytes)
            .usage(VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);
        LongBuffer pBuf = stack.mallocLong(1);
        if (VK10.vkCreateBuffer(vkDev, bInfo, null, pBuf) != VK10.VK_SUCCESS) return null;
        long buf = pBuf.get(0);

        VkMemoryRequirements reqs = VkMemoryRequirements.calloc(stack);
        VK10.vkGetBufferMemoryRequirements(vkDev, buf, reqs);
        int memType = findMemoryType(vkDev, stack, reqs.memoryTypeBits(), VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        if (memType < 0) {
            VK10.vkDestroyBuffer(vkDev, buf, null);
            return null;
        }
        VkMemoryAllocateInfo aInfo = VkMemoryAllocateInfo.calloc(stack)
            .sType$Default()
            .allocationSize(reqs.size())
            .memoryTypeIndex(memType);
        LongBuffer pMem = stack.mallocLong(1);
        if (VK10.vkAllocateMemory(vkDev, aInfo, null, pMem) != VK10.VK_SUCCESS) {
            VK10.vkDestroyBuffer(vkDev, buf, null);
            return null;
        }
        long mem = pMem.get(0);
        VK10.vkBindBufferMemory(vkDev, buf, mem, 0);
        return new long[]{ buf, mem };
    }

    private static long[] createRgba8Image(VkDevice vkDev, MemoryStack stack, int w, int h, int usage) {
        VkImageCreateInfo imgInfo = VkImageCreateInfo.calloc(stack)
            .sType$Default()
            .imageType(VK10.VK_IMAGE_TYPE_2D)
            .format(VK10.VK_FORMAT_R8G8B8A8_UNORM)
            .mipLevels(1)
            .arrayLayers(1)
            .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
            .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
            .usage(usage)
            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
            .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
        imgInfo.extent().width(w).height(h).depth(1);

        LongBuffer pImg = stack.mallocLong(1);
        if (VK10.vkCreateImage(vkDev, imgInfo, null, pImg) != VK10.VK_SUCCESS) return null;
        long img = pImg.get(0);

        VkMemoryRequirements reqs = VkMemoryRequirements.calloc(stack);
        VK10.vkGetImageMemoryRequirements(vkDev, img, reqs);
        int memType = findMemoryType(vkDev, stack, reqs.memoryTypeBits(), VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        if (memType < 0) {
            VK10.vkDestroyImage(vkDev, img, null);
            return null;
        }

        VkMemoryAllocateInfo allocInfo = VkMemoryAllocateInfo.calloc(stack)
            .sType$Default()
            .allocationSize(reqs.size())
            .memoryTypeIndex(memType);
        LongBuffer pMem = stack.mallocLong(1);
        if (VK10.vkAllocateMemory(vkDev, allocInfo, null, pMem) != VK10.VK_SUCCESS) {
            VK10.vkDestroyImage(vkDev, img, null);
            return null;
        }
        long mem = pMem.get(0);
        VK10.vkBindImageMemory(vkDev, img, mem, 0);

        VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack)
            .sType$Default()
            .image(img)
            .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
            .format(VK10.VK_FORMAT_R8G8B8A8_UNORM);
        viewInfo.subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
        LongBuffer pView = stack.mallocLong(1);
        if (VK10.vkCreateImageView(vkDev, viewInfo, null, pView) != VK10.VK_SUCCESS) {
            VK10.vkFreeMemory(vkDev, mem, null);
            VK10.vkDestroyImage(vkDev, img, null);
            return null;
        }
        return new long[]{ img, mem, pView.get(0) };
    }

    private static int findMemoryType(VkDevice vkDev, MemoryStack stack, int typeBits, int preferredFlags) {
        VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.calloc(stack);
        VK10.vkGetPhysicalDeviceMemoryProperties(vkDev.getPhysicalDevice(), memProps);
        int fallback = -1;
        for (int i = 0; i < memProps.memoryTypeCount(); i++) {
            if ((typeBits & (1 << i)) != 0) {
                if (fallback < 0) fallback = i;
                if ((memProps.memoryTypes(i).propertyFlags() & preferredFlags) == preferredFlags) {
                    return i;
                }
            }
        }
        return fallback;
    }

    private static long createPipelineLayout(VkDevice vkDev, MemoryStack stack, long setLayout, int pushBytes) {
        VkPushConstantRange.Buffer pcRange = VkPushConstantRange.calloc(1, stack)
            .stageFlags(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
            .offset(0)
            .size(pushBytes);
        VkPipelineLayoutCreateInfo plInfo = VkPipelineLayoutCreateInfo.calloc(stack)
            .sType$Default()
            .pSetLayouts(stack.longs(setLayout))
            .pPushConstantRanges(pcRange);
        LongBuffer pPl = stack.mallocLong(1);
        return (VK10.vkCreatePipelineLayout(vkDev, plInfo, null, pPl) == VK10.VK_SUCCESS) ? pPl.get(0) : 0L;
    }

    private static long createShaderModule(VkDevice vkDev, MemoryStack stack, byte[] spv) {
        ByteBuffer code = stack.malloc(spv.length);
        code.put(spv).flip();
        VkShaderModuleCreateInfo smInfo = VkShaderModuleCreateInfo.calloc(stack)
            .sType$Default()
            .pCode(code);
        LongBuffer pSm = stack.mallocLong(1);
        return (VK10.vkCreateShaderModule(vkDev, smInfo, null, pSm) == VK10.VK_SUCCESS) ? pSm.get(0) : 0L;
    }

    private static long createComputePipeline(VkDevice vkDev, MemoryStack stack, long module, long layout) {
        VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
            .sType$Default()
            .stage(VK10.VK_SHADER_STAGE_COMPUTE_BIT)
            .module(module)
            .pName(stack.UTF8("main"));
        VkComputePipelineCreateInfo.Buffer cpInfo = VkComputePipelineCreateInfo.calloc(1, stack)
            .sType$Default()
            .stage(stage)
            .layout(layout);
        LongBuffer pPipe = stack.mallocLong(1);
        return (VK10.vkCreateComputePipelines(vkDev, VK10.VK_NULL_HANDLE, cpInfo, null, pPipe) == VK10.VK_SUCCESS)
            ? pPipe.get(0) : 0L;
    }

    private static void ensureReflection() {
        if (reflectDone) return;
        synchronized (McmtfgFramePipeline.class) {
            if (reflectDone) return;
            try {
                Class<?> sc = VulkanGpuSurface.class;
                fSwapchain = sc.getDeclaredField("swapchain"); fSwapchain.setAccessible(true);
                fSwapchainImages = sc.getDeclaredField("swapchainImages"); fSwapchainImages.setAccessible(true);
                fAcquireSems = sc.getDeclaredField("acquireSemaphores"); fAcquireSems.setAccessible(true);
                fCurrAcquireSem = sc.getDeclaredField("currentAcquireSemaphore"); fCurrAcquireSem.setAccessible(true);
                fPresentSems = sc.getDeclaredField("presentSemaphores"); fPresentSems.setAccessible(true);
                fCurrImageIdx = sc.getDeclaredField("currentImageIndex"); fCurrImageIdx.setAccessible(true);
                fPresentQueue = sc.getDeclaredField("presentQueue"); fPresentQueue.setAccessible(true);
                fSwapchainSuboptimal = sc.getDeclaredField("swapchainSuboptimal"); fSwapchainSuboptimal.setAccessible(true);
                fSwapchainOutOfDate = sc.getDeclaredField("swapchainOutOfDate"); fSwapchainOutOfDate.setAccessible(true);

                Class<?> ec = VulkanCommandEncoder.class;
                fSubmitSemaphore = ec.getDeclaredField("submitSemaphore"); fSubmitSemaphore.setAccessible(true);
                fCurrentSubmitIndex = ec.getDeclaredField("currentSubmitIndex"); fCurrentSubmitIndex.setAccessible(true);
                mAllocTransientCb = ec.getDeclaredMethod("allocateAndBeginTransientCommandBuffer");
                mAllocTransientCb.setAccessible(true);
                mExecuteCb = ec.getDeclaredMethod("execute", VkCommandBuffer.class);
                mExecuteCb.setAccessible(true);

                reflectOk = true;
            } catch (Throwable t) {
                McmtfgMod.LOGGER.error("MC-MTFG: Failed to reflect RenderPearl Vulkan handles", t);
                reflectOk = false;
            } finally {
                reflectDone = true;
            }
        }
    }

    private void initZeroCopyBridge(VulkanDevice device) {
        try {
            int packSpvBytes = readResourceLength("/assets/mcmtfg/shaders/fg_pack_low.comp.spv");
            int warpSpvBytes = readResourceLength("/assets/mcmtfg/shaders/fg_warp_blend.comp.spv");
            int lowBytes = FgMtkNpuBridge.getLowAllocBytes();
            int flowBytes = FgMtkNpuBridge.getFlowAllocBytes();

            long[] lo = FgMtkNpuBridge.createAhbVulkanBuffer(device.vkDevice(), lowBytes);
            long[] fl = FgMtkNpuBridge.createAhbVulkanBuffer(device.vkDevice(), flowBytes);
            if (lo == null || fl == null) {
                if (lo != null) FgMtkNpuBridge.destroyAhbVulkanBuffer(device.vkDevice(), lo);
                if (fl != null) FgMtkNpuBridge.destroyAhbVulkanBuffer(device.vkDevice(), fl);
                McmtfgMod.LOGGER.warn("MC-MTFG: Zero-Copy AHB Vulkan buffer import failed (packSpv={}B warpSpv={}B)", packSpvBytes, warpSpvBytes);
                return;
            }

            int regRc = FgMtkNpuBridge.registerSlot(0, lo[0], fl[0]);
            if (regRc != 0) {
                FgMtkNpuBridge.destroyAhbVulkanBuffer(device.vkDevice(), lo);
                FgMtkNpuBridge.destroyAhbVulkanBuffer(device.vkDevice(), fl);
                McmtfgMod.LOGGER.warn("MC-MTFG: Zero-Copy AHB slot 0 MDLA register failed rc={}", regRc);
                return;
            }

            slot0Low = lo;
            slot0Flow = fl;
            zeroCopyReady = true;
            McmtfgMod.LOGGER.info(
                "MC-MTFG: Zero-Copy AHB<->Vulkan<->MDLA slot 0 READY | lowVkBuf=0x{} ({}B) | flowVkBuf=0x{} ({}B) | spv=({}B, {}B)",
                Long.toHexString(lo[1]), lo[3], Long.toHexString(fl[1]), fl[3], packSpvBytes, warpSpvBytes
            );
        } catch (Throwable t) {
            McmtfgMod.LOGGER.error("MC-MTFG: Exception during Zero-Copy AHB init", t);
        }
    }

    private void updateFpsCounter() {
        long now = System.nanoTime();
        if (fpsWindowStartNs == 0L) {
            fpsWindowStartNs = now;
        }
        fpsWindowFrames++;
        long elapsed = now - fpsWindowStartNs;
        if (elapsed >= 500_000_000L) {
            float sec = (float) elapsed / 1_000_000_000.0f;
            measuredFps = fpsWindowFrames / sec;
            outputFps = (fpsWindowFrames + fpsWindowGenFrames) / sec;
            fpsWindowFrames = 0;
            fpsWindowGenFrames = 0;
            fpsWindowStartNs = now;
        }
    }

    private static byte[] readResourceBytes(String path) {
        try (InputStream in = McmtfgFramePipeline.class.getResourceAsStream(path)) {
            return (in != null) ? in.readAllBytes() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int readResourceLength(String path) {
        byte[] b = readResourceBytes(path);
        return (b != null) ? b.length : -1;
    }

    public void recordMaliTimeoutRecovery() { maliTimeoutRecoveries++; }
    public boolean isZeroCopyReady()        { return zeroCopyReady; }
    public long getLastVkImage()            { return lastVkImage; }
    public int getSrcWidth()                { return srcWidth; }
    public int getSrcHeight()               { return srcHeight; }
    public float getMeasuredFps()           { return measuredFps; }
    public float getOutputFps()             { return outputFps > 0.0f ? outputFps : measuredFps; }
    public long getTotalBlits()             { return totalBlits; }
    public long getGeneratedFrames()        { return generatedFrames; }
    public float getLastNpuMs()             { return lastNpuMs; }
    public int getMaliTimeoutRecoveries()   { return maliTimeoutRecoveries; }

    public String getShortStatus() {
        String res = (srcWidth > 0 && srcHeight > 0) ? (srcWidth + "x" + srcHeight) : "init";
        String npu = zeroCopyReady
            ? String.format(java.util.Locale.ROOT, "NPU:%.1fms", lastNpuMs)
            : (FgMtkNpuBridge.isNpuReady() ? "NPU:ON" : "GPU");
        float dispFps = (McmtfgConfig.get().fgMode != McmtfgConfig.FgMode.OFF && generatedFrames > 0)
            ? measuredFps * 2.0f : measuredFps;
        return String.format(
            java.util.Locale.ROOT,
            "%.0f FPS | %s | %s | Mobs: %d",
            dispFps, res, npu, MotionStateTracker.get().getActiveMovingCount()
        );
    }
}
