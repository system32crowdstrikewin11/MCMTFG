package io.github.mcmtfg.gpu;

/**
 * Runtime Vulkan/OpenGL capability profile.
 * Shader and descriptor layouts stay within the tightest common baseline
 * across Mali (proprietary + PanVK) and Adreno (proprietary SM-X216B + Turnip):
 *   - maxBoundDescriptorSets <= 4
 *   - maxPushConstantsSize   <= 128 bytes
 *   - No hard requirement on logicOp, wideLines, sparseBinding, or shaderInt64.
 */
public final class VulkanProfileCaps {
    public static final int SAFE_MAX_DESCRIPTOR_SETS = 4;
    public static final int SAFE_MAX_PUSH_CONSTANT_BYTES = 128;

    private static volatile boolean probed = false;
    private static volatile boolean vulkanActive = false;
    private static volatile String deviceName = "unknown";
    private static volatile String driverName = "unknown";

    // Optional extensions/features probed dynamically at runtime
    private static volatile boolean hasAhbExternalMemory = false;
    private static volatile boolean hasQueueFamilyForeign = false;
    private static volatile boolean hasShaderFloat16 = false;
    private static volatile boolean hasDynamicRendering = false;
    private static volatile boolean hasSync2 = false;
    private static volatile int subgroupSize = 16;

    private VulkanProfileCaps() {}

    public static void recordVulkanDevice(
        String devName,
        String drvName,
        boolean ahbExt,
        boolean foreignQueueExt,
        boolean fp16,
        boolean dynRender,
        boolean sync2,
        int sgSize
    ) {
        deviceName = devName != null ? devName : "unknown";
        driverName = drvName != null ? drvName : "unknown";
        hasAhbExternalMemory = ahbExt;
        hasQueueFamilyForeign = foreignQueueExt;
        hasShaderFloat16 = fp16;
        hasDynamicRendering = dynRender;
        hasSync2 = sync2;
        subgroupSize = sgSize > 0 ? sgSize : 16;
        vulkanActive = true;
        probed = true;
    }

    public static void recordOpenGlFallback(String devName) {
        deviceName = devName != null ? devName : "OpenGL";
        driverName = "OpenGL";
        vulkanActive = false;
        hasAhbExternalMemory = false;
        hasQueueFamilyForeign = false;
        probed = true;
    }

    public static boolean isProbed()               { return probed; }
    public static boolean isVulkanActive()         { return vulkanActive; }
    public static boolean canZeroCopyAhb()         { return vulkanActive && hasAhbExternalMemory; }
    public static boolean hasQueueFamilyForeign()  { return hasQueueFamilyForeign; }
    public static boolean hasShaderFloat16()       { return hasShaderFloat16; }
    public static boolean hasDynamicRendering()    { return hasDynamicRendering; }
    public static boolean hasSync2()               { return hasSync2; }
    public static int getSubgroupSize()            { return subgroupSize; }
    public static String getDeviceName()           { return deviceName; }
    public static String getDriverName()           { return driverName; }

    public static boolean isPanVk() {
        String n = getDeviceName();
        return isVulkanActive() && n != null && n.toLowerCase(java.util.Locale.ROOT).contains("panvk");
    }

    public static boolean isProprietaryMali() {
        String n = getDeviceName();
        return isVulkanActive() && n != null && n.toLowerCase(java.util.Locale.ROOT).contains("mali") && !isPanVk();
    }
}
