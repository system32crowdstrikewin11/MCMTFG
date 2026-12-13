package io.github.mcmtfg.mixin;

import io.github.mcmtfg.config.McmtfgConfig;
import io.github.mcmtfg.gpu.McmtfgFramePipeline;
import io.github.mcmtfg.npu.FgMtkNpuBridge;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphics;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Locale;

@Mixin(Gui.class)
public abstract class HudOverlayMixin {
    @Shadow @Final private Minecraft minecraft;

    @Inject(method = "render", at = @At("TAIL"))
    private void mcmtfg$renderFpsHud(GuiGraphics graphics, DeltaTracker deltaTracker, CallbackInfo ci) {
        McmtfgConfig cfg = McmtfgConfig.get();
        if (!cfg.showHudOverlay || this.minecraft == null || this.minecraft.options.hideGui) {
            return;
        }
        Font font = this.minecraft.font;
        if (font == null) {
            return;
        }

        McmtfgFramePipeline pipe = McmtfgFramePipeline.get();
        int baseFps = Math.round(pipe.getMeasuredFps());
        int outFps = Math.round(pipe.getOutputFps());
        boolean fgOn = cfg.fgMode != McmtfgConfig.FgMode.OFF;

        String line1 = fgOn
            ? String.format(Locale.ROOT, "BASE %d  ->  FG %d FPS", baseFps, outFps)
            : String.format(Locale.ROOT, "BASE %d FPS  (FG OFF)", baseFps);

        String backend = pipe.isZeroCopyReady()
            ? String.format(Locale.ROOT, "NPU %.1fms", pipe.getLastNpuMs())
            : (FgMtkNpuBridge.isNpuReady() ? "NPU READY" : "GPU");
        String line2 = String.format(
            Locale.ROOT,
            "MC-MTFG | %s | %s | GEN: %d",
            cfg.fgMode.label, backend, pipe.getGeneratedFrames()
        );

        int w1 = font.width(line1);
        int w2 = font.width(line2);
        int boxW = Math.max(w1, w2) + 12;
        int boxH = 26;
        int x = 6;
        int y = 6;

        // Semi-transparent dark panel with green (FG active) or gray (FG off) left accent bar
        graphics.fill(x, y, x + boxW, y + boxH, 0xB8000000);
        graphics.fill(x, y, x + 3, y + boxH, fgOn ? 0xFF22E568 : 0xFF888888);

        graphics.drawString(font, line1, x + 7, y + 4, fgOn ? 0xFF4CFF88 : 0xFFFFFFFF, true);
        graphics.drawString(font, line2, x + 7, y + 15, 0xFFCCCCCC, true);
    }
}
