package io.github.mcmtfg.npu;

import io.github.mcmtfg.McmtfgMod;
import org.lwjgl.vulkan.VkDevice;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public final class FgMtkNpuBridge {
    private static final String TMP_STAGE_DIR = "/data/local/tmp/mcmtfg";

    private static volatile boolean jniLoaded = false;
    private static volatile boolean npuReady = false;
    private static volatile int connFd = -1;
    private static volatile int lowW = 0, lowH = 0, flowW = 0, flowH = 0;
    private static volatile int lowAllocBytes = 0, flowAllocBytes = 0;
    private static volatile Process daemonProc = null;

    private FgMtkNpuBridge() {}

    public static void init() {
        String arch = System.getProperty("os.arch", "").toLowerCase();
        if (!arch.contains("aarch64") && !arch.contains("arm64")) {
            McmtfgMod.LOGGER.info("MC-MTFG: Non-ARM64 host ({}); pure-GPU depth-reprojection mode.", arch);
            return;
        }
        Thread t = new Thread(FgMtkNpuBridge::bootstrapAsync, "MC-MTFG-NPU-Init");
        t.setDaemon(true);
        t.start();
    }

    private static void bootstrapAsync() {
        Path stageDir = null;
        int listenFd = -1;
        try {
            stageDir = Files.createTempDirectory("mcmtfg_");
            Path jniSo = extractResource("/natives/arm64-v8a/libmcmtfg_jni.so", stageDir.resolve("libmcmtfg_jni.so"));
            Path npudBin = extractResource("/natives/arm64-v8a/mcmtfg_npud", stageDir.resolve("mcmtfg_npud"));
            Path modelFile = extractResource("/assets/mcmtfg/models/rife_256x144.fgbin", stageDir.resolve("rife_256x144.fgbin"));
            if (jniSo == null || npudBin == null || modelFile == null) {
                McmtfgMod.LOGGER.info("MC-MTFG: Bundled ARM64 NPU assets missing; pure-GPU mode.");
                return;
            }

            System.load(jniSo.toAbsolutePath().toString());
            jniLoaded = true;

            String sockName = "mcmtfg_" + ProcessHandle.current().pid();
            listenFd = nativeListenSocket(sockName);
            if (listenFd < 0) {
                McmtfgMod.LOGGER.warn("MC-MTFG: Failed to bind @{}; pure-GPU fallback.", sockName);
                return;
            }

            String rootCmd = String.format(
                "mkdir -p %s && cp -f '%s' %s/mcmtfg_npud && cp -f '%s' %s/rife_256x144.fgbin && " +
                "chmod 755 %s/mcmtfg_npud && chmod 644 %s/rife_256x144.fgbin && " +
                "exec %s/mcmtfg_npud --connect %s %s/rife_256x144.fgbin",
                TMP_STAGE_DIR,
                npudBin.toAbsolutePath(), TMP_STAGE_DIR,
                modelFile.toAbsolutePath(), TMP_STAGE_DIR,
                TMP_STAGE_DIR, TMP_STAGE_DIR,
                TMP_STAGE_DIR, sockName, TMP_STAGE_DIR
            );

            Process proc = new ProcessBuilder("su", "-c", rootCmd)
                .redirectErrorStream(true)
                .start();
            daemonProc = proc;

            int[] dims = new int[6];
            long deadlineMs = System.currentTimeMillis() + 15_000L;
            int accepted = -1;
            while (System.currentTimeMillis() < deadlineMs) {
                int r = nativeAcceptStep(listenFd, 250, dims);
                if (r >= 0) {
                    accepted = r;
                    break;
                }
                if (r == -1 || !proc.isAlive()) {
                    break;
                }
            }

            nativeClose(listenFd);
            listenFd = -1;

            if (accepted < 0) {
                String out = readShortOutput(proc);
                McmtfgMod.LOGGER.info("MC-MTFG: MDLA 5.0 NPU unavailable (pure-GPU fallback). su exit/log: {}", out);
                proc.destroyForcibly();
                return;
            }

            connFd = accepted;
            lowW = dims[0];
            lowH = dims[1];
            flowW = dims[2];
            flowH = dims[3];
            lowAllocBytes = dims[4];
            flowAllocBytes = dims[5];

            String selfTest = nativeSelfTest(connFd, lowW, lowH, lowAllocBytes, flowAllocBytes);
            npuReady = selfTest != null && selfTest.startsWith("PASS");
            McmtfgMod.LOGGER.info("MC-MTFG: Reverse-connect MDLA 5.0 ready={} | {}", npuReady, selfTest);

            Runtime.getRuntime().addShutdownHook(new Thread(FgMtkNpuBridge::shutdown, "MC-MTFG-NPU-Stop"));
        } catch (Throwable t) {
            McmtfgMod.LOGGER.info("MC-MTFG: NPU init skipped (pure-GPU fallback): {}", t.toString());
        } finally {
            if (listenFd >= 0) nativeClose(listenFd);
            if (stageDir != null) {
                try {
                    Files.deleteIfExists(stageDir.resolve("mcmtfg_npud"));
                    Files.deleteIfExists(stageDir.resolve("rife_256x144.fgbin"));
                } catch (Throwable ignored) {}
            }
        }
    }

    public static void shutdown() {
        npuReady = false;
        int fd = connFd;
        connFd = -1;
        if (fd >= 0 && jniLoaded) nativeClose(fd);
        Process p = daemonProc;
        daemonProc = null;
        if (p != null && p.isAlive()) p.destroy();
    }

    private static Path extractResource(String resPath, Path dst) throws Exception {
        try (InputStream in = FgMtkNpuBridge.class.getResourceAsStream(resPath)) {
            if (in == null) return null;
            Files.copy(in, dst, StandardCopyOption.REPLACE_EXISTING);
            dst.toFile().deleteOnExit();
            return dst;
        }
    }

    private static String readShortOutput(Process p) {
        try {
            if (p.getInputStream().available() > 0) {
                byte[] buf = p.getInputStream().readNBytes(512);
                return new String(buf).trim();
            }
            return p.isAlive() ? "timeout waiting for MDLA connect" : ("exit=" + p.exitValue());
        } catch (Throwable t) {
            return t.getMessage();
        }
    }

    public static boolean isJniLoaded() { return jniLoaded; }
    public static boolean isNpuReady()  { return npuReady; }
    public static int getConnFd()       { return connFd; }
    public static int getLowW()         { return lowW; }
    public static int getLowH()         { return lowH; }
    public static int getFlowW()        { return flowW; }
    public static int getFlowH()        { return flowH; }
    public static int getLowAllocBytes()  { return lowAllocBytes; }
    public static int getFlowAllocBytes() { return flowAllocBytes; }

    public static int registerSlot(int slot, long lowAhbPtr, long flowAhbPtr) {
        return (npuReady && connFd >= 0) ? nativeRegisterSlot(connFd, slot, lowAhbPtr, flowAhbPtr) : -1;
    }

    public static float runSlot(int slot) {
        return (npuReady && connFd >= 0) ? nativeRunSlot(connFd, slot) : -1.0f;
    }

    public static long[] createAhbVulkanBuffer(VkDevice vkDevice, int sizeBytes) {
        if (!jniLoaded || vkDevice == null || sizeBytes <= 0) return null;
        long[] out = new long[4];
        int rc = nativeCreateAhbVkBuffer(
            vkDevice.address(),
            vkDevice.getCapabilities().vkGetDeviceProcAddr,
            sizeBytes,
            out
        );
        if (rc != 0) {
            McmtfgMod.LOGGER.warn("MC-MTFG: createAhbVulkanBuffer({}) failed rc={}", sizeBytes, rc);
            return null;
        }
        return out;
    }

    public static void destroyAhbVulkanBuffer(VkDevice vkDevice, long[] handles) {
        if (!jniLoaded || handles == null || handles.length < 3) return;
        long devAddr = (vkDevice != null) ? vkDevice.address() : 0L;
        long getProc = (vkDevice != null) ? vkDevice.getCapabilities().vkGetDeviceProcAddr : 0L;
        nativeDestroyAhbVkBuffer(devAddr, getProc, handles[0], handles[1], handles[2]);
    }

    private static native int nativeListenSocket(String sockName);
    private static native int nativeCreateAhbVkBuffer(long vkDevicePtr, long getDeviceProcAddrPtr, int sizeBytes, long[] outHandles);
    private static native void nativeDestroyAhbVkBuffer(long vkDevicePtr, long getDeviceProcAddrPtr, long ahbPtr, long vkBuf, long vkMem);
    private static native int nativeAcceptStep(int listenFd, int timeoutMs, int[] outDims);
    private static native int nativeRegisterSlot(int connFd, int slot, long lowAhbPtr, long flowAhbPtr);
    private static native float nativeRunSlot(int connFd, int slot);
    private static native String nativeSelfTest(int connFd, int lowW, int lowH, int lowAlloc, int flowAlloc);
    private static native void nativeClose(int fd);
}
