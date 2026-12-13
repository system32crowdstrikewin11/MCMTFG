package io.github.mcmtfg.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import io.github.mcmtfg.McmtfgMod;
import io.github.mcmtfg.gpu.VulkanProfileCaps;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkExtensionProperties;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan13Features;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.IntBuffer;

@Mixin(VulkanDevice.class)
public abstract class VulkanDeviceMixin {
    @Shadow
    @Final
    private VkDevice vkDevice;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void mcmtfg$probeVulkanCaps(CallbackInfo ci) {
        if (this.vkDevice == null) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDevice phys = this.vkDevice.getPhysicalDevice();
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceProperties(phys, props);

            String devName = props.deviceNameString();
            int apiVer = props.apiVersion();
            int major = (apiVer >>> 22) & 0x7F;
            int minor = (apiVer >>> 12) & 0x3FF;
            int patch = apiVer & 0xFFF;

            boolean hasAhb = false;
            boolean hasForeignQ = false;
            boolean hasExtDivisor = false;
            boolean hasKhrDivisor = false;
            IntBuffer extCount = stack.mallocInt(1);
            if (VK10.vkEnumerateDeviceExtensionProperties(phys, (String) null, extCount, null) == VK10.VK_SUCCESS
                && extCount.get(0) > 0) {
                VkExtensionProperties.Buffer exts = VkExtensionProperties.calloc(extCount.get(0), stack);
                if (VK10.vkEnumerateDeviceExtensionProperties(phys, (String) null, extCount, exts) == VK10.VK_SUCCESS) {
                    for (int i = 0; i < exts.capacity(); i++) {
                        String name = exts.get(i).extensionNameString();
                        if ("VK_ANDROID_external_memory_android_hardware_buffer".equals(name)) hasAhb = true;
                        else if ("VK_EXT_queue_family_foreign".equals(name)) hasForeignQ = true;
                        else if ("VK_EXT_vertex_attribute_divisor".equals(name)) hasExtDivisor = true;
                        else if ("VK_KHR_vertex_attribute_divisor".equals(name)) hasKhrDivisor = true;
                    }
                }
            }

            boolean fp16 = false;
            boolean dynRender = false;
            boolean sync2 = false;
            int sgSize = 16;

            if (major > 1 || (major == 1 && minor >= 1)) {
                VkPhysicalDeviceSubgroupProperties sgProps = VkPhysicalDeviceSubgroupProperties.calloc(stack)
                    .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES);
                VkPhysicalDeviceProperties2 props2 = VkPhysicalDeviceProperties2.calloc(stack)
                    .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
                    .pNext(sgProps.address());
                VK11.vkGetPhysicalDeviceProperties2(phys, props2);
                if (sgProps.subgroupSize() > 0) sgSize = sgProps.subgroupSize();

                VkPhysicalDeviceFeatures2 feats2 = VkPhysicalDeviceFeatures2.calloc(stack)
                    .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2);
                VkPhysicalDeviceVulkan12Features f12 = null;
                VkPhysicalDeviceVulkan13Features f13 = null;

                if (major > 1 || minor >= 2) {
                    f12 = VkPhysicalDeviceVulkan12Features.calloc(stack)
                        .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES);
                    feats2.pNext(f12.address());
                }
                if (major > 1 || minor >= 3) {
                    f13 = VkPhysicalDeviceVulkan13Features.calloc(stack)
                        .sType(VK13.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES);
                    if (f12 != null) f12.pNext(f13.address());
                    else feats2.pNext(f13.address());
                }

                VK11.vkGetPhysicalDeviceFeatures2(phys, feats2);
                VkPhysicalDeviceFeatures f10 = feats2.features();
                McmtfgMod.LOGGER.info(
                    "MC-MTFG: GPU VK10 Feats | mdi={} | logicOp={} | indepBlend={} | dualSrc={} | depthClamp={} | nonSolid={} | fragStore={} | cubeArr={} | extDivisor={} | khrDivisor={}",
                    f10.multiDrawIndirect(), f10.logicOp(), f10.independentBlend(), f10.dualSrcBlend(),
                    f10.depthClamp(), f10.fillModeNonSolid(), f10.fragmentStoresAndAtomics(), f10.imageCubeArray(),
                    hasExtDivisor, hasKhrDivisor
                );
                if (f12 != null) fp16 = f12.shaderFloat16();
                if (f13 != null) {
                    dynRender = f13.dynamicRendering();
                    sync2 = f13.synchronization2();
                }
            }

            VulkanProfileCaps.recordVulkanDevice(
                devName, "Vulkan " + major + "." + minor + "." + patch,
                hasAhb, hasForeignQ, fp16, dynRender, sync2, sgSize
            );
            McmtfgMod.LOGGER.info(
                "MC-MTFG: GPU Caps | dev={} | vk={}.{}.{} | ahb={} | foreignQ={} | fp16={} | dynRender={} | sync2={} | sg={}",
                devName, major, minor, patch, hasAhb, hasForeignQ, fp16, dynRender, sync2, sgSize
            );
        } catch (Throwable t) {
            McmtfgMod.LOGGER.warn("MC-MTFG: Vulkan capability probe skipped: {}", t.toString());
        }
    }
}
