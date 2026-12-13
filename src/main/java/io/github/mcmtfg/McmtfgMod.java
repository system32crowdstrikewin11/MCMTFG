package io.github.mcmtfg;

import io.github.mcmtfg.config.McmtfgConfig;
import io.github.mcmtfg.npu.FgMtkNpuBridge;
import net.fabricmc.api.ClientModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class McmtfgMod implements ClientModInitializer {
    public static final String MOD_ID = "mcmtfg";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitializeClient() {
        LOGGER.info("MC-MTFG [m2c-r11] initializing (Mali Vulkan unlock + Engine-MV/NPU FG)...");
        McmtfgConfig.load();
        FgMtkNpuBridge.init();
    }
}
