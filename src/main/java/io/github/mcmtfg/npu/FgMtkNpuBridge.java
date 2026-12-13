package io.github.mcmtfg.npu;

import io.github.mcmtfg.McmtfgMod;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public final class FgMtkNpuBridge {
    private static volatile boolean jniLoaded = false;
    private static volatile boolean daemonOnline = false;

    private FgMtkNpuBridge() {}

    public static void init() {
        String arch = System.getProperty("os.arch", "").toLowerCase();
        if (!arch.contains("aarch64") && !arch.contains("arm64")) {
            McmtfgMod.LOGGER.info("MC-MTFG: Non-ARM64 host ({}); running in pure-GPU mode.", arch);
            return;
        }
        try (InputStream in = FgMtkNpuBridge.class.getResourceAsStream("/natives/arm64-v8a/libmcmtfg_jni.so")) {
            if (in == null) {
                McmtfgMod.LOGGER.info("MC-MTFG: No bundled libmcmtfg_jni.so found; pure-GPU mode.");
                return;
            }
            Path tmp = Files.createTempFile("libmcmtfg_jni_", ".so");
            tmp.toFile().deleteOnExit();
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            System.load(tmp.toAbsolutePath().toString());
            jniLoaded = true;
            String info = nativeProbeDaemon();
            daemonOnline = info != null && info.startsWith("ONLINE");
            McmtfgMod.LOGGER.info("MC-MTFG JNI loaded | fgmtkd probe: {}", info);
        } catch (Throwable t) {
            McmtfgMod.LOGGER.warn("MC-MTFG JNI init skipped (pure-GPU fallback): {}", t.toString());
        }
    }

    public static boolean isJniLoaded() { return jniLoaded; }
    public static boolean isDaemonOnline() { return daemonOnline; }

    private static native String nativeProbeDaemon();
}
