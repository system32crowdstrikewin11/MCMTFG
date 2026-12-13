package io.github.mcmtfg.gpu;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import io.github.mcmtfg.McmtfgMod;
import io.github.mcmtfg.config.McmtfgConfig;
import io.github.mcmtfg.motion.MotionStateTracker;

/**
 * Milestone 2C frame pipeline anchor.
 * Intercepts the finished scene VkImage right before VulkanGpuSurface.blitFromTexture().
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

    public void recordMaliTimeoutRecovery() {
        maliTimeoutRecoveries++;
    }

    public long getLastVkImage()          { return lastVkImage; }
    public int getSrcWidth()              { return srcWidth; }
    public int getSrcHeight()             { return srcHeight; }
    public float getMeasuredFps()         { return measuredFps; }
    public long getTotalBlits()           { return totalBlits; }
    public int getMaliTimeoutRecoveries() { return maliTimeoutRecoveries; }

    public String getShortStatus() {
        String res = (srcWidth > 0 && srcHeight > 0) ? (srcWidth + "x" + srcHeight) : "init";
        return String.format(
            java.util.Locale.ROOT,
            "%.0f FPS | %s | Mobs: %d",
            measuredFps, res, MotionStateTracker.get().getActiveMovingCount()
        );
    }
}
