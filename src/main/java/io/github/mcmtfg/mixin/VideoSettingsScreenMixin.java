package io.github.mcmtfg.mixin;

import io.github.mcmtfg.ui.McmtfgConfigScreen;
import io.github.mcmtfg.ui.McmtfgScreens;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VideoSettingsScreen.class)
public abstract class VideoSettingsScreenMixin extends Screen {
    @Unique
    private Button mcmtfg$settingsButton;

    protected VideoSettingsScreenMixin(Component title) {
        super(title);
    }

    @Unique
    private int mcmtfg$btnX() {
        int btnW = 92;
        int rightOfDone = this.width / 2 + 106;
        return (rightOfDone + btnW <= this.width - 4) ? rightOfDone : Math.max(4, this.width - btnW - 4);
    }

    @Unique
    private int mcmtfg$btnY() {
        return Math.max(6, this.height - 27);
    }

    @Inject(method = "addTitle", at = @At("TAIL"))
    private void mcmtfg$addSettingsButton(CallbackInfo ci) {
        this.mcmtfg$settingsButton = Button.builder(
            Component.literal("MC-MTFG..."),
            btn -> {
                if (this.minecraft != null) {
                    McmtfgScreens.open(this.minecraft, new McmtfgConfigScreen((Screen) (Object) this));
                }
            }
        ).bounds(this.mcmtfg$btnX(), this.mcmtfg$btnY(), 92, 20).build();
        this.addRenderableWidget(this.mcmtfg$settingsButton);
    }

    @Inject(method = "repositionElements", at = @At("TAIL"))
    private void mcmtfg$repositionSettingsButton(CallbackInfo ci) {
        if (this.mcmtfg$settingsButton != null) {
            this.mcmtfg$settingsButton.setPosition(this.mcmtfg$btnX(), this.mcmtfg$btnY());
        }
    }
}
