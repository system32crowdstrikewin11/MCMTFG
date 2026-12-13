#include "mcmtfg_ipc.hpp"

#define VK_NO_PROTOTYPES
#define VK_USE_PLATFORM_ANDROID_KHR
#include <android/hardware_buffer.h>
#include <vulkan/vulkan.h>

#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <jni.h>
#include <poll.h>
#include <signal.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

constexpr uint64_t U_CPU_R   = AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN;
constexpr uint64_t U_CPU_W   = AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN;
constexpr uint64_t U_GPU_BUF = AHARDWAREBUFFER_USAGE_GPU_DATA_BUFFER;

struct AhbApi {
    int  (*alloc)(const AHardwareBuffer_Desc*, AHardwareBuffer**) = nullptr;
    void (*rel)(AHardwareBuffer*) = nullptr;
    int  (*lock)(AHardwareBuffer*, uint64_t, int32_t, const ARect*, void**) = nullptr;
    int  (*unlk)(AHardwareBuffer*, int32_t*) = nullptr;
    int  (*sendH)(const AHardwareBuffer*, int) = nullptr;
    bool loaded = false;

    bool ensure() {
        if (loaded) return alloc && rel && lock && unlk && sendH;
        loaded = true;
        void* h = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
        if (!h) return false;
        alloc = (decltype(alloc))dlsym(h, "AHardwareBuffer_allocate");
        rel   = (decltype(rel))dlsym(h, "AHardwareBuffer_release");
        lock  = (decltype(lock))dlsym(h, "AHardwareBuffer_lock");
        unlk  = (decltype(unlk))dlsym(h, "AHardwareBuffer_unlock");
        sendH = (decltype(sendH))dlsym(h, "AHardwareBuffer_sendHandleToUnixSocket");
        return alloc && rel && lock && unlk && sendH;
    }
};

static AhbApi gAhb;

static uint16_t f2h(float f) {
    uint32_t u = 0; std::memcpy(&u, &f, 4);
    uint32_t s = (u >> 16) & 0x8000u;
    int e = int((u >> 23) & 0xFFu) - 112;
    uint32_t m = u & 0x7FFFFFu;
    if (e <= 0) return uint16_t(s);
    if (e >= 31) return uint16_t(s | 0x7C00u);
    return uint16_t(s | (uint32_t(e) << 10) | (m >> 13));
}

static float h2f(uint16_t h) {
    uint32_t s = (h >> 15) & 1u, e = (h >> 10) & 31u, m = h & 1023u;
    uint32_t f = (e == 0) ? 0u : ((s << 31) | ((e + 112u) << 23) | (m << 13));
    float v = 0.0f; std::memcpy(&v, &f, 4); return v;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_mcmtfg_npu_FgMtkNpuBridge_nativeListenSocket(JNIEnv* env, jclass, jstring jName) {
    signal(SIGPIPE, SIG_IGN);
    const char* name = env->GetStringUTFChars(jName, nullptr);
    if (!name) return -1;

    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd >= 0) {
        sockaddr_un addr{};
        addr.sun_family = AF_UNIX;
        std::strncpy(addr.sun_path + 1, name, sizeof(addr.sun_path) - 2);
        socklen_t len = static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + 1 + std::strlen(name));
        if (bind(fd, reinterpret_cast<sockaddr*>(&addr), len) != 0 || listen(fd, 1) != 0) {
            close(fd);
            fd = -1;
        }
    }
    env->ReleaseStringUTFChars(jName, name);
    return fd;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_mcmtfg_npu_FgMtkNpuBridge_nativeAcceptStep(
    JNIEnv* env, jclass, jint listenFd, jint timeoutMs, jintArray outDims
) {
    if (listenFd < 0) return -1;
    pollfd pfd{listenFd, POLLIN, 0};
    int pr = poll(&pfd, 1, timeoutMs);
    if (pr == 0) return -2;
    if (pr < 0) return -1;

    int cfd = accept(listenFd, nullptr, nullptr);
    if (cfd < 0) return -1;

    mcmtfg::HelloMsg hello{};
    if (!mcmtfg::recvAll(cfd, &hello, sizeof(hello)) || hello.magic != mcmtfg::IPC_MAGIC) {
        close(cfd);
        return -1;
    }

    if (outDims && env->GetArrayLength(outDims) >= 6) {
        jint dims[6] = {
            static_cast<jint>(hello.lowW),
            static_cast<jint>(hello.lowH),
            static_cast<jint>(hello.flowW),
            static_cast<jint>(hello.flowH),
            static_cast<jint>(hello.lowAllocBytes),
            static_cast<jint>(hello.flowAllocBytes),
        };
        env->SetIntArrayRegion(outDims, 0, 6, dims);
    }
    return cfd;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_mcmtfg_npu_FgMtkNpuBridge_nativeRegisterSlot(
    JNIEnv*, jclass, jint connFd, jint slot, jlong lowAhbPtr, jlong flowAhbPtr
) {
    if (connFd < 0 || !gAhb.ensure() || !lowAhbPtr || !flowAhbPtr) return -1;
    mcmtfg::ReqMsg req{mcmtfg::OP_REG_SLOT, static_cast<uint32_t>(slot), 0, 0};
    if (!mcmtfg::sendAll(connFd, &req, sizeof(req))) return -2;
    auto* lo = reinterpret_cast<const AHardwareBuffer*>(static_cast<uintptr_t>(lowAhbPtr));
    auto* fl = reinterpret_cast<const AHardwareBuffer*>(static_cast<uintptr_t>(flowAhbPtr));
    if (gAhb.sendH(lo, connFd) != 0 || gAhb.sendH(fl, connFd) != 0) return -3;
    mcmtfg::RepMsg rep{};
    if (!mcmtfg::recvAll(connFd, &rep, sizeof(rep))) return -4;
    return rep.status;
}

extern "C" JNIEXPORT jfloat JNICALL
Java_io_github_mcmtfg_npu_FgMtkNpuBridge_nativeRunSlot(JNIEnv*, jclass, jint connFd, jint slot) {
    if (connFd < 0) return -1.0f;
    mcmtfg::ReqMsg req{mcmtfg::OP_RUN_SLOT, static_cast<uint32_t>(slot), 0, 0};
    if (!mcmtfg::sendAll(connFd, &req, sizeof(req))) return -2.0f;
    mcmtfg::RepMsg rep{};
    if (!mcmtfg::recvAll(connFd, &rep, sizeof(rep))) return -3.0f;
    return (rep.status == 0) ? rep.npuMs : -static_cast<float>(rep.status < 0 ? -rep.status : 10);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_mcmtfg_npu_FgMtkNpuBridge_nativeCreateAhbVkBuffer(
    JNIEnv* env,
    jclass,
    jlong vkDevicePtr,
    jlong getDeviceProcAddrPtr,
    jint sizeBytes,
    jlongArray outHandles
) {
    if (!vkDevicePtr || !getDeviceProcAddrPtr || sizeBytes <= 0 || !outHandles ||
        env->GetArrayLength(outHandles) < 4 || !gAhb.ensure()) {
        return -1;
    }

    auto dev = reinterpret_cast<VkDevice>(static_cast<uintptr_t>(vkDevicePtr));
    auto getProc = reinterpret_cast<PFN_vkGetDeviceProcAddr>(static_cast<uintptr_t>(getDeviceProcAddrPtr));

    auto pCreateBuf   = reinterpret_cast<PFN_vkCreateBuffer>(getProc(dev, "vkCreateBuffer"));
    auto pDestroyBuf  = reinterpret_cast<PFN_vkDestroyBuffer>(getProc(dev, "vkDestroyBuffer"));
    auto pGetBufReq   = reinterpret_cast<PFN_vkGetBufferMemoryRequirements>(getProc(dev, "vkGetBufferMemoryRequirements"));
    auto pGetAhbProps = reinterpret_cast<PFN_vkGetAndroidHardwareBufferPropertiesANDROID>(
        getProc(dev, "vkGetAndroidHardwareBufferPropertiesANDROID"));
    auto pAllocMem    = reinterpret_cast<PFN_vkAllocateMemory>(getProc(dev, "vkAllocateMemory"));
    auto pFreeMem     = reinterpret_cast<PFN_vkFreeMemory>(getProc(dev, "vkFreeMemory"));
    auto pBindBufMem  = reinterpret_cast<PFN_vkBindBufferMemory>(getProc(dev, "vkBindBufferMemory"));

    if (!pCreateBuf || !pDestroyBuf || !pGetBufReq || !pGetAhbProps || !pAllocMem || !pFreeMem || !pBindBufMem) {
        return -2;
    }

    AHardwareBuffer_Desc desc{};
    desc.width  = static_cast<uint32_t>(sizeBytes);
    desc.height = 1;
    desc.layers = 1;
    desc.format = AHARDWAREBUFFER_FORMAT_BLOB;
    desc.usage  = U_GPU_BUF;

    AHardwareBuffer* ahb = nullptr;
    if (gAhb.alloc(&desc, &ahb) != 0 || !ahb) {
        return -3;
    }

    VkAndroidHardwareBufferPropertiesANDROID ahbProps{};
    ahbProps.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID;
    VkResult vr = pGetAhbProps(dev, ahb, &ahbProps);
    if (vr != VK_SUCCESS || ahbProps.memoryTypeBits == 0) {
        gAhb.rel(ahb);
        return -4;
    }

    VkExternalMemoryBufferCreateInfo extBuf{};
    extBuf.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO;
    extBuf.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;

    VkBufferCreateInfo bufInfo{};
    bufInfo.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    bufInfo.pNext = &extBuf;
    bufInfo.size = static_cast<VkDeviceSize>(sizeBytes);
    bufInfo.usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT |
                    VK_BUFFER_USAGE_TRANSFER_SRC_BIT |
                    VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    bufInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;

    VkBuffer vkBuf = VK_NULL_HANDLE;
    vr = pCreateBuf(dev, &bufInfo, nullptr, &vkBuf);
    if (vr != VK_SUCCESS || vkBuf == VK_NULL_HANDLE) {
        gAhb.rel(ahb);
        return -5;
    }

    VkMemoryRequirements memReqs{};
    pGetBufReq(dev, vkBuf, &memReqs);

    uint32_t usableBits = ahbProps.memoryTypeBits & memReqs.memoryTypeBits;
    if (usableBits == 0) usableBits = ahbProps.memoryTypeBits;
    uint32_t memTypeIdx = static_cast<uint32_t>(__builtin_ctz(usableBits));

    VkImportAndroidHardwareBufferInfoANDROID importInfo{};
    importInfo.sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID;
    importInfo.buffer = ahb;

    VkMemoryDedicatedAllocateInfo dedInfo{};
    dedInfo.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO;
    dedInfo.pNext = &importInfo;
    dedInfo.buffer = vkBuf;

    VkMemoryAllocateInfo allocInfo{};
    allocInfo.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    allocInfo.pNext = &dedInfo;
    allocInfo.allocationSize = ahbProps.allocationSize;
    allocInfo.memoryTypeIndex = memTypeIdx;

    VkDeviceMemory vkMem = VK_NULL_HANDLE;
    vr = pAllocMem(dev, &allocInfo, nullptr, &vkMem);
    if (vr != VK_SUCCESS || vkMem == VK_NULL_HANDLE) {
        pDestroyBuf(dev, vkBuf, nullptr);
        gAhb.rel(ahb);
        return -6;
    }

    vr = pBindBufMem(dev, vkBuf, vkMem, 0);
    if (vr != VK_SUCCESS) {
        pFreeMem(dev, vkMem, nullptr);
        pDestroyBuf(dev, vkBuf, nullptr);
        gAhb.rel(ahb);
        return -7;
    }

    jlong res[4] = {
        static_cast<jlong>(reinterpret_cast<uintptr_t>(ahb)),
        static_cast<jlong>(reinterpret_cast<uintptr_t>(vkBuf)),
        static_cast<jlong>(reinterpret_cast<uintptr_t>(vkMem)),
        static_cast<jlong>(ahbProps.allocationSize)
    };
    env->SetLongArrayRegion(outHandles, 0, 4, res);
    return 0;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_mcmtfg_npu_FgMtkNpuBridge_nativeDestroyAhbVkBuffer(
    JNIEnv*,
    jclass,
    jlong vkDevicePtr,
    jlong getDeviceProcAddrPtr,
    jlong ahbPtr,
    jlong vkBufHandle,
    jlong vkMemHandle
) {
    if (vkDevicePtr && getDeviceProcAddrPtr) {
        auto dev = reinterpret_cast<VkDevice>(static_cast<uintptr_t>(vkDevicePtr));
        auto getProc = reinterpret_cast<PFN_vkGetDeviceProcAddr>(static_cast<uintptr_t>(getDeviceProcAddrPtr));
        auto pDestroyBuf = reinterpret_cast<PFN_vkDestroyBuffer>(getProc(dev, "vkDestroyBuffer"));
        auto pFreeMem    = reinterpret_cast<PFN_vkFreeMemory>(getProc(dev, "vkFreeMemory"));
        if (pDestroyBuf && vkBufHandle) pDestroyBuf(dev, reinterpret_cast<VkBuffer>(static_cast<uintptr_t>(vkBufHandle)), nullptr);
        if (pFreeMem && vkMemHandle)    pFreeMem(dev, reinterpret_cast<VkDeviceMemory>(static_cast<uintptr_t>(vkMemHandle)), nullptr);
    }
    if (ahbPtr && gAhb.ensure()) {
        gAhb.rel(reinterpret_cast<AHardwareBuffer*>(static_cast<uintptr_t>(ahbPtr)));
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_mcmtfg_npu_FgMtkNpuBridge_nativeSelfTest(
    JNIEnv* env, jclass, jint connFd, jint lowW, jint lowH, jint lowAlloc, jint flowAlloc
) {
    if (connFd < 0 || !gAhb.ensure()) {
        return env->NewStringUTF("FAIL (no AHB API or connFd)");
    }
    AHardwareBuffer_Desc dl{static_cast<uint32_t>(lowAlloc), 1, 1, AHARDWAREBUFFER_FORMAT_BLOB, U_GPU_BUF, 0, 0, 0};
    AHardwareBuffer_Desc df{static_cast<uint32_t>(flowAlloc), 1, 1, AHARDWAREBUFFER_FORMAT_BLOB, U_GPU_BUF, 0, 0, 0};
    AHardwareBuffer *bl = nullptr, *bf = nullptr;
    if (gAhb.alloc(&dl, &bl) != 0 || gAhb.alloc(&df, &bf) != 0 || !bl || !bf) {
        if (bl) gAhb.rel(bl);
        if (bf) gAhb.rel(bf);
        return env->NewStringUTF("FAIL (AHB alloc)");
    }

    void* ptr = nullptr;
    if (gAhb.lock(bl, U_CPU_W, -1, nullptr, &ptr) == 0 && ptr) {
        uint16_t* p = static_cast<uint16_t*>(ptr);
        for (int y = 0; y < lowH; ++y) {
            for (int x = 0; x < lowW; ++x) {
                float v0 = (((x + 64) % 32) < 16) ? 0.9f : 0.1f;
                float v1 = (((x + 64 - 4) % 32) < 16) ? 0.9f : 0.1f;
                size_t idx = (size_t(y) * lowW + x) * 8;
                p[idx + 0] = f2h(v0); p[idx + 1] = f2h(v0 * 0.8f); p[idx + 2] = f2h(1.0f - v0);
                p[idx + 3] = f2h(v1); p[idx + 4] = f2h(v1 * 0.8f); p[idx + 5] = f2h(1.0f - v1);
                p[idx + 6] = f2h(0.5f); p[idx + 7] = 0;
            }
        }
        gAhb.unlk(bl, nullptr);
    }

    constexpr uint32_t TEST_SLOT = mcmtfg::MAX_NPU_SLOTS - 1u;
    mcmtfg::ReqMsg reg{mcmtfg::OP_REG_SLOT, TEST_SLOT, 0, 0};
    mcmtfg::RepMsg rep{};
    bool ok = mcmtfg::sendAll(connFd, &reg, sizeof(reg)) &&
              gAhb.sendH(bl, connFd) == 0 &&
              gAhb.sendH(bf, connFd) == 0 &&
              mcmtfg::recvAll(connFd, &rep, sizeof(rep)) && rep.status == 0;

    float npuMs = -1.0f;
    if (ok) {
        mcmtfg::ReqMsg run{mcmtfg::OP_RUN_SLOT, TEST_SLOT, 0, 0};
        ok = mcmtfg::sendAll(connFd, &run, sizeof(run)) &&
             mcmtfg::recvAll(connFd, &rep, sizeof(rep)) && rep.status == 0;
        npuMs = rep.npuMs;
    }

    double s0 = 0.0, s1 = 0.0, s2 = 0.0, s3 = 0.0, mask = 0.0, mx = 0.0;
    int cnt = 0;
    if (ok && gAhb.lock(bf, U_CPU_R, -1, nullptr, &ptr) == 0 && ptr) {
        const uint16_t* p = static_cast<const uint16_t*>(ptr);
        for (int y = lowH / 3; y < (lowH * 2) / 3; ++y) {
            for (int x = lowW / 3; x < (lowW * 2) / 3; ++x) {
                size_t idx = (size_t(y) * lowW + x) * 8;
                float v0 = h2f(p[idx + 0]), v1 = h2f(p[idx + 1]);
                float v2 = h2f(p[idx + 2]), v3 = h2f(p[idx + 3]);
                s0 += v0; s1 += v1; s2 += v2; s3 += v3; mask += h2f(p[idx + 4]);
                if (std::abs(v0) > mx) mx = std::abs(v0);
                if (std::abs(v1) > mx) mx = std::abs(v1);
                ++cnt;
            }
        }
        gAhb.unlk(bf, nullptr);
    }

    mcmtfg::ReqMsg relReq{mcmtfg::OP_FREE_SLOT, TEST_SLOT, 0, 0};
    if (mcmtfg::sendAll(connFd, &relReq, sizeof(relReq))) {
        mcmtfg::recvAll(connFd, &rep, sizeof(rep));
    }
    gAhb.rel(bl);
    gAhb.rel(bf);

    char msg[224];
    if (ok && cnt > 0 && mx > 0.5) {
        std::snprintf(msg, sizeof(msg),
                      "PASS %dx%d | mdla=%.2fms | mv0=(%.2f,%.2f) mv1=(%.2f,%.2f) max=%.2f mask=%.2f",
                      lowW, lowH, npuMs, s0 / cnt, s1 / cnt, s2 / cnt, s3 / cnt, mx, mask / cnt);
    } else {
        std::snprintf(msg, sizeof(msg), "FAIL ok=%d cnt=%d max=%.2f ms=%.2f", ok ? 1 : 0, cnt, mx, npuMs);
    }
    return env->NewStringUTF(msg);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_mcmtfg_npu_FgMtkNpuBridge_nativeClose(JNIEnv*, jclass, jint fd) {
    if (fd >= 0) close(fd);
}
