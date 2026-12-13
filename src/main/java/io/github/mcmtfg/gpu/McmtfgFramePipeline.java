package io.github.mcmtfg.gpu;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import io.github.mcmtfg.McmtfgMod;
import io.github.mcmtfg.config.McmtfgConfig;
import io.github.mcmtfg.motion.MotionStateTracker;
import io.github.mcmtfg.npu.FgMtkNpuBridge;

import java.io.InputStream;

/**
 * Milestone 3A frame pipeline anchor.
 * Verifies Zero-Copy AHB<->Vulkan<->MDLA slot binding + SPIR-V compute assets on the live device.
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
    private volatile int maliTimeoutRecoveries = 0;

    private volatile boolean zeroCopyProbed = false;
    private volatile boolean zeroCopyReady = false;
    private long[] slot0Low = null;  // [ahbPtr, vkBuf, vkMem, allocSize]
    private long[] slot0Flow = null; // [ahbPtr, vkBuf, vkMem, allocSize]

    private McmtfgFramePipeline() {}

    public static McmtfgFramePipeline get() {
        return INSTANCE;
    }

    public void onPreSwapchainBlit(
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

        if (changed && vkImage != 0L) {
            McmtfgMod.LOGGER.info(
                "MC-MTFG: Live frame hook active | vkImage=0x{} | src={}x{} -> swap={}x{} | AHB={} | FG={} ({})",
                Long.toHexString(vkImage), width, height, swapW, swapH,
                VulkanProfileCaps.canZeroCopyAhb(),
                McmtfgConfig.get().fgMode, McmtfgConfig.get().fgMultiplier
            );
        }

        if (!zeroCopyProbed && device != null && VulkanProfileCaps.canZeroCopyAhb() && FgMtkNpuBridge.isNpuReady()) {
            zeroCopyProbed = true;
            initZeroCopyBridge(device);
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

    private static int readResourceLength(String path) {
        try (InputStream in = McmtfgFramePipeline.class.getResourceAsStream(path)) {
            return (in != null) ? in.readAllBytes().length : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    public void recordMaliTimeoutRecovery() { maliTimeoutRecoveries++; }
    public boolean isZeroCopyReady()        { return zeroCopyReady; }
    public long getLastVkImage()            { return lastVkImage; }
    public int getSrcWidth()                { return srcWidth; }
    public int getSrcHeight()               { return srcHeight; }
    public float getMeasuredFps()           { return measuredFps; }
    public long getTotalBlits()             { return totalBlits; }
    public int getMaliTimeoutRecoveries()   { return maliTimeoutRecoveries; }

    public String getShortStatus() {
        String res = (srcWidth > 0 && srcHeight > 0) ? (srcWidth + "x" + srcHeight) : "init";
        String npu = zeroCopyReady ? "NPU:ZC" : (FgMtkNpuBridge.isNpuReady() ? "NPU:ON" : "GPU");
        return String.format(
            java.util.Locale.ROOT,
            "%.0f FPS | %s | %s | Mobs: %d",
            measuredFps, res, npu, MotionStateTracker.get().getActiveMovingCount()
        );
    }
}
