package io.github.mcmtfg.gpu;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import io.github.mcmtfg.McmtfgMod;
import io.github.mcmtfg.config.McmtfgConfig;
import io.github.mcmtfg.motion.MotionStateTracker;
import io.github.mcmtfg.npu.FgMtkNpuBridge;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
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
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageSubresourceLayers;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkOffset3D;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.List;

/**
 * Milestone 3A Live 2x Frame Generation pipeline.
 * Captures scene history, runs pack -> MDLA 5.0 RIFE -> compute warp/blend,
 * and presents the interpolated frame ahead of the real frame on Mali/Adreno Vulkan.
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
    private volatile float measuredFps = 0.0f;
    private volatile long totalBlits = 0L;
    private volatile long generatedFrames = 0L;
    private volatile float lastNpuMs = 0.0f;
    private volatile int maliTimeoutRecoveries = 0;

    // Zero-copy AHB <-> Vulkan <-> MDLA slot 0
    private volatile boolean zeroCopyProbed = false;
    private volatile boolean zeroCopyReady = false;
    private long[] slot0Low = null;  // [ahbPtr, vkBuf, vkMem, allocSize]
    private long[] slot0Flow = null; // [ahbPtr, vkBuf, vkMem, allocSize]

    // Live FG Vulkan compute resources
    private boolean computeInitAttempted = false;
    private boolean computeReady = false;
    private VkDevice boundVkDevice = null;
    private int graphicsQueueFamily = 0;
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

    // Ping-pong scene history + interpolated RGBA8 output image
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
    private boolean loggedLiveFgActive = false;

    // Reflection handles for VulkanGpuSurface double-present
    private static volatile boolean surfReflectDone = false;
    private static Field fSwapchain;
    private static Field fSwapchainImages;
    private static Field fAcquireSems;
    private static Field fCurrAcquireSem;
    private static Field fPresentSems;
    private static Field fCurrImageIdx;
    private static Field fPresentQueue;

    private McmtfgFramePipeline() {}

    public static McmtfgFramePipeline get() {
        return INSTANCE;
    }

    public void onPreSwapchainBlit(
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

        boolean wantFg = (cfg.fgMode != McmtfgConfig.FgMode.OFF)
            && device != null && surface != null && vkImage != 0L
            && width > 0 && height > 0 && swapW > 0 && swapH > 0;

        if (!wantFg) {
            hasPrevFrame = false;
        } else {
            runLiveFrameGen(surface, device, vkImage, width, height, swapW, swapH, cfg);
        }

        long now = System.nanoTime();
        if (fpsWindowStartNs == 0L) {
            fpsWindowStartNs = now;
        }
        fpsWindowFrames++;
        long elapsed = now - fpsWindowStartNs;
        if (elapsed >= 500_000_000L) {
            measuredFps = (fpsWindowFrames * 1_000_000_000.0f) / (float) elapsed;
            fpsWindowFrames = 0;
            fpsWindowStartNs = now;
        }
    }

    private void runLiveFrameGen(
        VulkanGpuSurface surface,
        VulkanDevice device,
        long srcVkImage,
        int width,
        int height,
        int swapW,
        int swapH,
        McmtfgConfig cfg
    ) {
        try {
            VkDevice vkDev = device.vkDevice();
            if (!computeInitAttempted) {
                computeInitAttempted = true;
                computeReady = initComputePipelines(device);
            }
            if (!computeReady) {
                return;
            }
            if (width != allocW || height != allocH) {
                if (!recreateFrameImages(vkDev, width, height)) {
                    return;
                }
            }

            // Wait for RenderPearl's in-flight scene commands on graphicsQueue to finish
            device.graphicsQueue().waitIdle();

            int cIdx = currSlot;
            int pIdx = 1 - currSlot;

            // 1. Copy current rendered scene image into histImages[cIdx]
            if (!copySceneToHistory(vkDev, device.graphicsQueue().vkQueue(), srcVkImage, histImages[cIdx], width, height)) {
                hasPrevFrame = false;
                return;
            }

            if (!hasPrevFrame) {
                hasPrevFrame = true;
                currSlot = pIdx;
                return;
            }

            boolean useNpu = (cfg.fgMode == McmtfgConfig.FgMode.AUTO_NPU) && zeroCopyReady;
            boolean cameraCut = MotionStateTracker.get().isCameraCut();
            float npuMs = 0.0f;

            if (useNpu && !cameraCut) {
                // 2. Pack prev + curr -> slot0Low AHB buffer
                if (!dispatchPack(vkDev, device.graphicsQueue().vkQueue(), cIdx)) {
                    currSlot = pIdx;
                    return;
                }
                // 3. Execute RIFE on MediaTek MDLA 5.0 NPU
                npuMs = FgMtkNpuBridge.runSlot(0);
                if (npuMs < 0.0f) {
                    McmtfgMod.LOGGER.warn("MC-MTFG: MDLA runSlot(0) returned {}, falling back to camera-cut blend", npuMs);
                    cameraCut = true;
                } else {
                    lastNpuMs = npuMs;
                }
            } else if (!useNpu) {
                // GPU_REPROJECTION mode: zero-flow temporal blend if no NPU
                cameraCut = true;
            }

            // 4. Warp + blend onto interpImage, blit to acquired swapchain image, and present interpolated frame
            if (dispatchWarpAndPresent(surface, device, cIdx, width, height, swapW, swapH, cameraCut, cfg)) {
                generatedFrames++;
                if (!loggedLiveFgActive) {
                    loggedLiveFgActive = true;
                    McmtfgMod.LOGGER.info(
                        "MC-MTFG: LIVE 2x FRAME GENERATION ACTIVE | mode={} | npu={} | mdla={}ms | {}x{}",
                        cfg.fgMode, useNpu, String.format(java.util.Locale.ROOT, "%.2f", npuMs), width, height
                    );
                }
            }

            currSlot = pIdx;
        } catch (Throwable t) {
            McmtfgMod.LOGGER.error("MC-MTFG: Live FG frame error (falling back to native)", t);
            hasPrevFrame = false;
        }
    }

    private boolean copySceneToHistory(
        VkDevice vkDev,
        org.lwjgl.vulkan.VkQueue queue,
        long srcImage,
        long dstHistImage,
        int w,
        int h
    ) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK10.vkResetFences(vkDev, fgFence);
            VK10.vkResetCommandBuffer(fgCmdBuf, 0);
            VkCommandBufferBeginInfo bi = VkCommandBufferBeginInfo.calloc(stack)
                .sType$Default()
                .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            VK10.vkBeginCommandBuffer(fgCmdBuf, bi);

            VkImageMemoryBarrier.Buffer bPre = VkImageMemoryBarrier.calloc(2, stack);
            // srcImage: GENERAL -> TRANSFER_SRC_OPTIMAL
            bPre.get(0).sType$Default()
                .srcAccessMask(VK10.VK_ACCESS_MEMORY_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                .newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(srcImage);
            bPre.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);

            // dstHistImage: UNDEFINED -> TRANSFER_DST_OPTIMAL
            bPre.get(1).sType$Default()
                .srcAccessMask(0)
                .dstAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                .newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(dstHistImage);
            bPre.get(1).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);

            VK10.vkCmdPipelineBarrier(
                fgCmdBuf,
                VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, null, null, bPre
            );

            VkImageCopy.Buffer copy = VkImageCopy.calloc(1, stack);
            copy.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            copy.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            copy.get(0).extent().width(w).height(h).depth(1);
            VK10.vkCmdCopyImage(
                fgCmdBuf,
                srcImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                dstHistImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                copy
            );

            VkImageMemoryBarrier.Buffer bPost = VkImageMemoryBarrier.calloc(2, stack);
            // srcImage: TRANSFER_SRC_OPTIMAL -> GENERAL (so RenderPearl's blitFromTexture finds GENERAL)
            bPost.get(0).sType$Default()
                .srcAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
                .dstAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                .newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(srcImage);
            bPost.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);

            // dstHistImage: TRANSFER_DST_OPTIMAL -> SHADER_READ_ONLY_OPTIMAL
            bPost.get(1).sType$Default()
                .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .newLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(dstHistImage);
            bPost.get(1).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);

            VK10.vkCmdPipelineBarrier(
                fgCmdBuf,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT | VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                0, null, null, bPost
            );

            VK10.vkEndCommandBuffer(fgCmdBuf);
            return submitAndWaitFence(vkDev, queue);
        }
    }

    private boolean dispatchPack(VkDevice vkDev, org.lwjgl.vulkan.VkQueue queue, int cIdx) {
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
            pc.putInt(12, 1); // flipY=1 (RenderPearl scene image is bottom-up)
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
        VulkanGpuSurface surface,
        VulkanDevice device,
        int cIdx,
        int w,
        int h,
        int swapW,
        int swapH,
        boolean cameraCut,
        McmtfgConfig cfg
    ) {
        ensureSurfaceReflection();
        if (fSwapchain == null) return false;

        VkDevice vkDev = device.vkDevice();
        org.lwjgl.vulkan.VkQueue gfxQueue = device.graphicsQueue().vkQueue();

        try (MemoryStack stack = MemoryStack.stackPush()) {
            long swapchain = fSwapchain.getLong(surface);
            List<?> swapImages = (List<?>) fSwapchainImages.get(surface);
            long[] acquireSems = (long[]) fAcquireSems.get(surface);
            int currAcqIdx = fCurrAcquireSem.getInt(surface);
            long[] presentSems = (long[]) fPresentSems.get(surface);
            int currImgIdx = fCurrImageIdx.getInt(surface);
            org.lwjgl.vulkan.VkQueue presentQueue = (org.lwjgl.vulkan.VkQueue) fPresentQueue.get(surface);

            if (swapchain == 0L || currImgIdx < 0 || currImgIdx >= swapImages.size()) {
                return false;
            }
            long currSwapImg = ((Long) swapImages.get(currImgIdx)).longValue();
            long currAcqSem = acquireSems[currAcqIdx];
            long currPresSem = presentSems[currImgIdx];

            int flowW = Math.max(1, FgMtkNpuBridge.getFlowW());
            int flowH = Math.max(1, FgMtkNpuBridge.getFlowH());

            VK10.vkResetFences(vkDev, fgFence);
            VK10.vkResetCommandBuffer(fgCmdBuf, 0);
            VkCommandBufferBeginInfo bi = VkCommandBufferBeginInfo.calloc(stack)
                .sType$Default()
                .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            VK10.vkBeginCommandBuffer(fgCmdBuf, bi);

            // Transition interpImage -> GENERAL for compute imageStore
            VkImageMemoryBarrier.Buffer bInterpWrite = VkImageMemoryBarrier.calloc(1, stack);
            bInterpWrite.get(0).sType$Default()
                .srcAccessMask(0)
                .dstAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                .newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(interpImage);
            bInterpWrite.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            VK10.vkCmdPipelineBarrier(
                fgCmdBuf,
                VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                0, null, null, bInterpWrite
            );

            VK10.vkCmdBindPipeline(fgCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpPipeline);
            VK10.vkCmdBindDescriptorSets(
                fgCmdBuf, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, warpPipeLayout,
                0, stack.longs(warpDescSets[cIdx]), null
            );

            int flags = (cameraCut ? 1 : 0) | (cfg.splitScreenDebug ? 2 : 0) | 4; // bit2=flipY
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

            // Transition interpImage -> TRANSFER_SRC_OPTIMAL and currSwapImg -> TRANSFER_DST_OPTIMAL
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
                .image(currSwapImg);
            bBlit.get(1).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);

            VK10.vkCmdPipelineBarrier(
                fgCmdBuf,
                VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, null, null, bBlit
            );

            // Y-flipped blit identical to VulkanGpuSurface.blitFromTexture
            int bw = Math.min(swapW, w);
            int bh = Math.min(swapH, h);
            VkOffset3D.Buffer srcOff = VkOffset3D.calloc(2, stack);
            srcOff.get(0).set(0, 0, 0);
            srcOff.get(1).set(bw, bh, 1);
            VkOffset3D.Buffer dstOff = VkOffset3D.calloc(2, stack);
            dstOff.get(0).set(0, bh, 0);
            dstOff.get(1).set(bw, 0, 1);

            VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
            blit.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            blit.get(0).srcOffsets(srcOff);
            blit.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            blit.get(0).dstOffsets(dstOff);

            VK10.vkCmdBlitImage(
                fgCmdBuf,
                interpImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                currSwapImg, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                blit, VK10.VK_FILTER_NEAREST
            );

            // Transition currSwapImg -> PRESENT_SRC_KHR
            VkImageMemoryBarrier.Buffer bPres = VkImageMemoryBarrier.calloc(1, stack);
            bPres.get(0).sType$Default()
                .srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(0)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .newLayout(KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(currSwapImg);
            bPres.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            VK10.vkCmdPipelineBarrier(
                fgCmdBuf,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                0, null, null, bPres
            );

            VK10.vkEndCommandBuffer(fgCmdBuf);

            // Submit waiting on currAcqSem, signaling currPresSem
            PointerBuffer pCbs = stack.pointers(fgCmdBuf);
            VkSubmitInfo si = VkSubmitInfo.calloc(stack)
                .sType$Default()
                .waitSemaphoreCount(1)
                .pWaitSemaphores(stack.longs(currAcqSem))
                .pWaitDstStageMask(stack.ints(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT))
                .pCommandBuffers(pCbs)
                .pSignalSemaphores(stack.longs(currPresSem));

            int subRes = VK10.vkQueueSubmit(gfxQueue, si, fgFence);
            if (subRes != VK10.VK_SUCCESS) {
                McmtfgMod.LOGGER.warn("MC-MTFG: FG interp submit failed res={}", subRes);
                return false;
            }
            VK10.vkWaitForFences(vkDev, fgFence, true, 2_000_000_000L);

            // Present interpolated frame
            VkPresentInfoKHR pi = VkPresentInfoKHR.calloc(stack)
                .sType$Default()
                .pWaitSemaphores(stack.longs(currPresSem))
                .swapchainCount(1)
                .pSwapchains(stack.longs(swapchain))
                .pImageIndices(stack.ints(currImgIdx));
            int presRes = KHRSwapchain.vkQueuePresentKHR(presentQueue, pi);
            if (presRes != VK10.VK_SUCCESS && presRes != KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                return false;
            }

            // Acquire next swapchain image so RenderPearl's normal blitFromTexture + present displays the real frame
            int nextAcqIdx = (currAcqIdx + 1) % acquireSems.length;
            fCurrAcquireSem.setInt(surface, nextAcqIdx);
            IntBuffer pNextIdx = stack.mallocInt(1);
            int acqRes = KHRSwapchain.vkAcquireNextImageKHR(
                vkDev, swapchain, 2_000_000_000L, acquireSems[nextAcqIdx], VK10.VK_NULL_HANDLE, pNextIdx
            );
            if (acqRes == VK10.VK_SUCCESS || acqRes == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                fCurrImageIdx.setInt(surface, pNextIdx.get(0));
                return true;
            }
            return false;
        }
    }

    private boolean submitAndWaitFence(VkDevice vkDev, org.lwjgl.vulkan.VkQueue queue) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSubmitInfo si = VkSubmitInfo.calloc(stack)
                .sType$Default()
                .pCommandBuffers(stack.pointers(fgCmdBuf));
            int res = VK10.vkQueueSubmit(queue, si, fgFence);
            if (res != VK10.VK_SUCCESS) return false;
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
            boundVkDevice = vkDev;
            graphicsQueueFamily = device.graphicsQueue().queueFamilyIndex();

            try (MemoryStack stack = MemoryStack.stackPush()) {
                // Command pool + primary command buffer + fence
                VkCommandPoolCreateInfo cpInfo = VkCommandPoolCreateInfo.calloc(stack)
                    .sType$Default()
                    .flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                    .queueFamilyIndex(graphicsQueueFamily);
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

                VkFenceCreateInfo fInfo = VkFenceCreateInfo.calloc(stack).sType$Default();
                LongBuffer pFence = stack.mallocLong(1);
                if (VK10.vkCreateFence(vkDev, fInfo, null, pFence) != VK10.VK_SUCCESS) return false;
                fgFence = pFence.get(0);

                // Linear clamp sampler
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

                // Descriptor pool (4 sets total: 2 pack + 2 warp)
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

                // Pack descriptor set layout: 0=prevSampler, 1=currSampler, 2=lowSSBO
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

                // Warp descriptor set layout: 0=prevSampler, 1=currSampler, 2=flowSSBO, 3=outStorageImage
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

                // Allocate 2 pack sets + 2 warp sets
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

                // Pipeline layouts + compute pipelines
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

            long[] h0 = createRgba8Image(vkDev, stack, w, h,
                VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT);
            long[] h1 = createRgba8Image(vkDev, stack, w, h,
                VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT);
            long[] out = createRgba8Image(vkDev, stack, w, h,
                VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT);

            if (h0 == null || h1 == null || out == null) return false;

            histImages[0] = h0[0]; histMems[0] = h0[1]; histViews[0] = h0[2];
            histImages[1] = h1[0]; histMems[1] = h1[1]; histViews[1] = h1[2];
            interpImage = out[0]; interpMem = out[1]; interpView = out[2];

            // Update descriptor sets for cIdx = 0 (prev=1, curr=0) and cIdx = 1 (prev=0, curr=1)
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
                    writes.get(0).sType$Default().dstSet(packDescSets[cIdx]).dstBinding(0)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(img0);
                    writes.get(1).sType$Default().dstSet(packDescSets[cIdx]).dstBinding(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(img1);
                    writes.get(2).sType$Default().dstSet(packDescSets[cIdx]).dstBinding(2)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(bufLow);
                    VK10.vkUpdateDescriptorSets(vkDev, writes, null);
                }

                long flowBuf = (slot0Flow != null) ? slot0Flow[1] : (slot0Low != null ? slot0Low[1] : 0L);
                long flowRange = (slot0Flow != null) ? slot0Flow[3] : (slot0Low != null ? slot0Low[3] : 64L);

                VkDescriptorImageInfo.Buffer wImg0 = VkDescriptorImageInfo.calloc(1, stack)
                    .sampler(linearSampler).imageView(histViews[pIdx]).imageLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                VkDescriptorImageInfo.Buffer wImg1 = VkDescriptorImageInfo.calloc(1, stack)
                    .sampler(linearSampler).imageView(histViews[cIdx]).imageLayout(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                VkDescriptorImageInfo.Buffer wOut = VkDescriptorImageInfo.calloc(1, stack)
                    .imageView(interpView).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);

                if (flowBuf != 0L) {
                    VkDescriptorBufferInfo.Buffer wFlow = VkDescriptorBufferInfo.calloc(1, stack)
                        .buffer(flowBuf).offset(0).range(flowRange);
                    VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(4, stack);
                    writes.get(0).sType$Default().dstSet(warpDescSets[cIdx]).dstBinding(0)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(wImg0);
                    writes.get(1).sType$Default().dstSet(warpDescSets[cIdx]).dstBinding(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(wImg1);
                    writes.get(2).sType$Default().dstSet(warpDescSets[cIdx]).dstBinding(2)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(wFlow);
                    writes.get(3).sType$Default().dstSet(warpDescSets[cIdx]).dstBinding(3)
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

        VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.calloc(stack);
        VK10.vkGetPhysicalDeviceMemoryProperties(vkDev.getPhysicalDevice(), memProps);
        int memType = -1;
        int fallbackType = -1;
        for (int i = 0; i < memProps.memoryTypeCount(); i++) {
            if ((reqs.memoryTypeBits() & (1 << i)) != 0) {
                if (fallbackType < 0) fallbackType = i;
                if ((memProps.memoryTypes(i).propertyFlags() & VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0) {
                    memType = i;
                    break;
                }
            }
        }
        if (memType < 0) memType = fallbackType;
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

    private static void ensureSurfaceReflection() {
        if (surfReflectDone) return;
        synchronized (McmtfgFramePipeline.class) {
            if (surfReflectDone) return;
            try {
                Class<?> c = VulkanGpuSurface.class;
                fSwapchain = c.getDeclaredField("swapchain"); fSwapchain.setAccessible(true);
                fSwapchainImages = c.getDeclaredField("swapchainImages"); fSwapchainImages.setAccessible(true);
                fAcquireSems = c.getDeclaredField("acquireSemaphores"); fAcquireSems.setAccessible(true);
                fCurrAcquireSem = c.getDeclaredField("currentAcquireSemaphore"); fCurrAcquireSem.setAccessible(true);
                fPresentSems = c.getDeclaredField("presentSemaphores"); fPresentSems.setAccessible(true);
                fCurrImageIdx = c.getDeclaredField("currentImageIndex"); fCurrImageIdx.setAccessible(true);
                fPresentQueue = c.getDeclaredField("presentQueue"); fPresentQueue.setAccessible(true);
            } catch (Throwable t) {
                McmtfgMod.LOGGER.error("MC-MTFG: Failed to reflect VulkanGpuSurface fields", t);
            } finally {
                surfReflectDone = true;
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
