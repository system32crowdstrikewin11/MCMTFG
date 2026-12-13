package io.github.mcmtfg.ui;

import io.github.mcmtfg.config.McmtfgConfig;
import io.github.mcmtfg.gpu.McmtfgFramePipeline;
import io.github.mcmtfg.gpu.VulkanProfileCaps;
import io.github.mcmtfg.motion.MotionStateTracker;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

public final class McmtfgConfigScreen extends Screen {
    private static final float[] SHARPNESS_STEPS = { 0.00f, 0.25f, 0.50f, 0.75f, 1.00f };
    private final Screen parent;

    public McmtfgConfigScreen(Screen parent) {
        super(Component.literal("MC-MTFG Settings"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        McmtfgConfig cfg = McmtfgConfig.get();
        int colW = 150;
        int gap = 10;
        int fullW = colW * 2 + gap;
        int leftX = (this.width - fullW) / 2;
        int rightX = leftX + colW + gap;
        int y = Math.max(24, (this.height - 170) / 2);

        String backend = VulkanProfileCaps.isVulkanActive()
            ? "VK: " + VulkanProfileCaps.getDeviceName() + " | AHB: " + (VulkanProfileCaps.canZeroCopyAhb() ? "YES" : "NO")
            : "Backend: OpenGL Fallback";
        String banner = backend + " | " + McmtfgFramePipeline.get().getShortStatus();
        Button statusBtn = Button.builder(Component.literal(banner), b -> {})
            .bounds(leftX, y, fullW, 20)
            .build();
        statusBtn.active = false;
        this.addRenderableWidget(statusBtn);
        y += 28;

        this.addRenderableWidget(Button.builder(
            Component.literal("FG Mode: " + cfg.fgMode.label),
            b -> {
                cfg.fgMode = cfg.fgMode.next();
                McmtfgConfig.save();
                this.rebuildWidgets();
            }
        ).bounds(leftX, y, colW, 20).build());

        this.addRenderableWidget(Button.builder(
            Component.literal("Multiplier: " + cfg.fgMultiplier.label),
            b -> {
                cfg.fgMultiplier = cfg.fgMultiplier.next();
                McmtfgConfig.save();
                this.rebuildWidgets();
            }
        ).bounds(rightX, y, colW, 20).build());
        y += 24;

        this.addRenderableWidget(Button.builder(
            Component.literal("Upscaler: " + cfg.upscalerMode.label),
            b -> {
                cfg.upscalerMode = cfg.upscalerMode.next();
                McmtfgConfig.save();
                this.rebuildWidgets();
            }
        ).bounds(leftX, y, colW, 20).build());

        this.addRenderableWidget(Button.builder(
            Component.literal("Quality: " + cfg.upscaleQuality.label),
            b -> {
                cfg.upscaleQuality = cfg.upscaleQuality.next();
                McmtfgConfig.save();
                this.rebuildWidgets();
            }
        ).bounds(rightX, y, colW, 20).build());
        y += 24;

        this.addRenderableWidget(Button.builder(
            Component.literal("Mob MVs: " + (cfg.mobMotionVectors ? "ON" : "OFF")),
            b -> {
                cfg.mobMotionVectors = !cfg.mobMotionVectors;
                if (!cfg.mobMotionVectors) MotionStateTracker.get().resetHistory();
                McmtfgConfig.save();
                this.rebuildWidgets();
            }
        ).bounds(leftX, y, colW, 20).build());

        int sharpPct = Math.round(cfg.sharpness * 100.0f);
        this.addRenderableWidget(Button.builder(
            Component.literal("Sharpness: " + sharpPct + "%"),
            b -> {
                cfg.sharpness = nextSharpness(cfg.sharpness);
                McmtfgConfig.save();
                this.rebuildWidgets();
            }
        ).bounds(rightX, y, colW, 20).build());
        y += 24;

        this.addRenderableWidget(Button.builder(
            Component.literal("HUD Overlay: " + (cfg.showHudOverlay ? "ON" : "OFF")),
            b -> {
                cfg.showHudOverlay = !cfg.showHudOverlay;
                McmtfgConfig.save();
                this.rebuildWidgets();
            }
        ).bounds(leftX, y, colW, 20).build());

        this.addRenderableWidget(Button.builder(
            Component.literal("A/B Split Debug: " + (cfg.splitScreenDebug ? "ON" : "OFF")),
            b -> {
                cfg.splitScreenDebug = !cfg.splitScreenDebug;
                McmtfgConfig.save();
                this.rebuildWidgets();
            }
        ).bounds(rightX, y, colW, 20).build());
        y += 32;

        this.addRenderableWidget(Button.builder(
            Component.literal("Reset Defaults"),
            b -> {
                McmtfgConfig.resetDefaults();
                this.rebuildWidgets();
            }
        ).bounds(leftX, y, colW, 20).build());

        this.addRenderableWidget(Button.builder(
            Component.literal("Done"),
            b -> this.onClose()
        ).bounds(rightX, y, colW, 20).build());
    }

    private static float nextSharpness(float cur) {
        for (float step : SHARPNESS_STEPS) {
            if (step > cur + 0.01f) return step;
        }
        return SHARPNESS_STEPS[0];
    }

    @Override
    public void onClose() {
        McmtfgConfig.save();
        if (this.minecraft != null) {
            McmtfgScreens.open(this.minecraft, this.parent);
        }
    }
}
