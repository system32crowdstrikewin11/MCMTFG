package io.github.mcmtfg.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import io.github.mcmtfg.McmtfgMod;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Files;
import java.nio.file.Path;

public final class McmtfgConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("mcmtfg.json");

    public enum FgMode {
        OFF("Off"),
        AUTO_NPU("MediaTek NPU (Auto)"),
        GPU_REPROJECTION("GPU Reprojection");

        public final String label;
        FgMode(String label) { this.label = label; }
        public FgMode next() {
            FgMode[] v = values();
            return v[(ordinal() + 1) % v.length];
        }
    }

    public enum FgMultiplier {
        X2("2x"),
        X3("3x"),
        ADAPTIVE("Adaptive");

        public final String label;
        FgMultiplier(String label) { this.label = label; }
        public FgMultiplier next() {
            FgMultiplier[] v = values();
            return v[(ordinal() + 1) % v.length];
        }
    }

    public enum UpscalerMode {
        OFF("Off"),
        SGSR2("SGSR 2 (Temporal)"),
        FSR3("FSR 3 (Temporal)");

        public final String label;
        UpscalerMode(String label) { this.label = label; }
        public UpscalerMode next() {
            UpscalerMode[] v = values();
            return v[(ordinal() + 1) % v.length];
        }
    }

    public enum UpscaleQuality {
        NATIVE("Native (1.0x)", 1.00f),
        QUALITY("Quality (0.67x)", 0.67f),
        BALANCED("Balanced (0.59x)", 0.59f),
        PERFORMANCE("Performance (0.50x)", 0.50f);

        public final String label;
        public final float scale;
        UpscaleQuality(String label, float scale) {
            this.label = label;
            this.scale = scale;
        }
        public UpscaleQuality next() {
            UpscaleQuality[] v = values();
            return v[(ordinal() + 1) % v.length];
        }
    }

    public FgMode fgMode = FgMode.AUTO_NPU;
    public FgMultiplier fgMultiplier = FgMultiplier.X2;
    public UpscalerMode upscalerMode = UpscalerMode.OFF;
    public UpscaleQuality upscaleQuality = UpscaleQuality.QUALITY;
    public boolean mobMotionVectors = true;
    public float sharpness = 0.25f;
    public boolean showHudOverlay = true;
    public boolean splitScreenDebug = false;

    private static volatile McmtfgConfig instance = new McmtfgConfig();

    public static McmtfgConfig get() {
        return instance;
    }

    public static void load() {
        try {
            if (Files.exists(CONFIG_PATH)) {
                String json = Files.readString(CONFIG_PATH);
                McmtfgConfig loaded = GSON.fromJson(json, McmtfgConfig.class);
                if (loaded != null) {
                    loaded.sanitize();
                    instance = loaded;
                    McmtfgMod.LOGGER.info("MC-MTFG: Loaded config (fg={}, mult={}, upscaler={}, mobMV={})",
                        loaded.fgMode, loaded.fgMultiplier, loaded.upscalerMode, loaded.mobMotionVectors);
                    return;
                }
            }
            save();
        } catch (Throwable t) {
            McmtfgMod.LOGGER.warn("MC-MTFG: Failed to load config, using defaults: {}", t.toString());
            instance = new McmtfgConfig();
        }
    }

    public static void save() {
        try {
            instance.sanitize();
            Files.createDirectories(CONFIG_PATH.getParent());
            Files.writeString(CONFIG_PATH, GSON.toJson(instance));
        } catch (Throwable t) {
            McmtfgMod.LOGGER.warn("MC-MTFG: Failed to save config: {}", t.toString());
        }
    }

    public static void resetDefaults() {
        instance = new McmtfgConfig();
        save();
    }

    private void sanitize() {
        if (fgMode == null) fgMode = FgMode.AUTO_NPU;
        if (fgMultiplier == null) fgMultiplier = FgMultiplier.X2;
        if (upscalerMode == null) upscalerMode = UpscalerMode.OFF;
        if (upscaleQuality == null) upscaleQuality = UpscaleQuality.QUALITY;
        if (Float.isNaN(sharpness) || sharpness < 0.0f) sharpness = 0.0f;
        if (sharpness > 1.0f) sharpness = 1.0f;
    }
}
