package io.github.mcmtfg.ui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

public final class McmtfgScreens {
    private McmtfgScreens() {}

    public static void open(Minecraft mc, Screen screen) {
        if (mc != null && mc.gui != null) {
            mc.gui.setScreen(screen);
        }
    }
}
