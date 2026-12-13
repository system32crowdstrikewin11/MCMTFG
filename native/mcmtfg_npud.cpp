#include "fgmtk_model.hpp"
#include "mcmtfg_ipc.hpp"

#include <algorithm>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <dirent.h>
#include <dlfcn.h>
#include <signal.h>
#include <string>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>
#include <vector>

struct AHardwareBuffer;
struct NeuronModel;
struct NeuronCompilation;
struct NeuronExecution;
struct NeuronMemory;
struct NeuronDevice;
struct NeuronOperandType {
    int32_t type;
    uint32_t dimCnt;
    const uint32_t* dims;
    float scale;
    int32_t zp;
};

static void* loadNeuronLib() {
    const char* fixed[] = {
        "/vendor/lib64/mt6897/libneuron_adapter_mgvi.so",
        "libneuron_adapter_mgvi.so",
        "libneuron_adapter.so",
        "/vendor/lib64/libneuron_adapter_mgvi.so",
        "/vendor/lib64/libneuron_adapter.so",
    };
    for (const char* p : fixed) {
        if (void* h = dlopen(p, RTLD_NOW | RTLD_LOCAL)) return h;
    }
    if (DIR* dir = opendir("/vendor/lib64")) {
        while (dirent* ent = readdir(dir)) {
            if (std::strncmp(ent->d_name, "mt", 2) != 0) continue;
            std::string base = std::string("/vendor/lib64/") + ent->d_name + "/";
            for (const char* lib : {"libneuron_adapter_mgvi.so", "libneuron_adapter.so"}) {
                if (void* h = dlopen((base + lib).c_str(), RTLD_NOW | RTLD_LOCAL)) {
                    closedir(dir);
                    return h;
                }
            }
        }
        closedir(dir);
    }
    return nullptr;
}

static int connectAbstract(const char* name) {
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    std::strncpy(addr.sun_path + 1, name, sizeof(addr.sun_path) - 2);
    socklen_t len = static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + 1 + std::strlen(name));
    for (int i = 0; i < 40; ++i) {
        if (connect(fd, reinterpret_cast<sockaddr*>(&addr), len) == 0) return fd;
        usleep(25000);
    }
    close(fd);
    return -1;
}

struct SlotState {
    AHardwareBuffer* lowAhb  = nullptr;
    AHardwareBuffer* flowAhb = nullptr;
    NeuronMemory*    inMem   = nullptr;
    NeuronMemory*    outMem  = nullptr;
    bool             ready   = false;
};

int main(int argc, char** argv) {
    signal(SIGPIPE, SIG_IGN);
    if (argc < 4 || std::strcmp(argv[1], "--connect") != 0) {
        std::fprintf(stderr, "Usage: %s --connect <abstract_socket> <model.fgbin>\n", argv[0]);
        return 2;
    }
    const char* sockName  = argv[2];
    const char* modelPath = argv[3];

    void* alib = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
    auto aRel  = alib ? (void(*)(AHardwareBuffer*))dlsym(alib, "AHardwareBuffer_release") : nullptr;
    auto aRecv = alib ? (int(*)(int, AHardwareBuffer**))dlsym(alib, "AHardwareBuffer_recvHandleFromUnixSocket") : nullptr;
    if (!aRel || !aRecv) {
        std::fprintf(stderr, "[mcmtfg_npud] libandroid.so AHB symbols missing\n");
        return 3;
    }

    void* nlib = loadNeuronLib();
    if (!nlib) {
        std::fprintf(stderr, "[mcmtfg_npud] libneuron_adapter not found (non-MediaTek device?)\n");
        return 4;
    }

    auto getDC   = (int(*)(uint32_t*))dlsym(nlib, "Neuron_getDeviceCount");
    auto getD    = (int(*)(uint32_t, NeuronDevice**))dlsym(nlib, "Neuron_getDevice");
    auto dName   = (int(*)(const NeuronDevice*, const char**))dlsym(nlib, "NeuronDevice_getName");
    auto mNew    = (int(*)(NeuronModel**))dlsym(nlib, "NeuronModel_create");
    auto mFree   = (void(*)(NeuronModel*))dlsym(nlib, "NeuronModel_free");
    auto mAddO   = (int(*)(NeuronModel*, const NeuronOperandType*))dlsym(nlib, "NeuronModel_addOperand");
    auto mSetV   = (int(*)(NeuronModel*, int32_t, const void*, size_t))dlsym(nlib, "NeuronModel_setOperandValue");
    auto mAddOp  = (int(*)(NeuronModel*, int32_t, uint32_t, const uint32_t*, uint32_t, const uint32_t*))dlsym(nlib, "NeuronModel_addOperation");
    auto mIO     = (int(*)(NeuronModel*, uint32_t, const uint32_t*, uint32_t, const uint32_t*))dlsym(nlib, "NeuronModel_identifyInputsAndOutputs");
    auto mFin    = (int(*)(NeuronModel*))dlsym(nlib, "NeuronModel_finish");
    auto cNew    = (int(*)(const NeuronModel*, const NeuronDevice* const*, uint32_t, NeuronCompilation**))dlsym(nlib, "NeuronCompilation_createForDevices");
    auto cFree   = (void(*)(NeuronCompilation*))dlsym(nlib, "NeuronCompilation_free");
    auto cPref   = (int(*)(NeuronCompilation*, int32_t))dlsym(nlib, "NeuronCompilation_setPreference");
    auto cPrio   = (int(*)(NeuronCompilation*, int32_t))dlsym(nlib, "NeuronCompilation_setPriority");
    auto cFin    = (int(*)(NeuronCompilation*))dlsym(nlib, "NeuronCompilation_finish");
    auto cInP    = (int(*)(NeuronCompilation*, int32_t, size_t*))dlsym(nlib, "NeuronCompilation_getInputPaddedSize");
    auto cOutP   = (int(*)(NeuronCompilation*, int32_t, size_t*))dlsym(nlib, "NeuronCompilation_getOutputPaddedSize");
    auto eNew    = (int(*)(NeuronCompilation*, NeuronExecution**))dlsym(nlib, "NeuronExecution_create");
    auto eFree   = (void(*)(NeuronExecution*))dlsym(nlib, "NeuronExecution_free");
    auto eBoost  = (int(*)(NeuronExecution*, uint8_t))dlsym(nlib, "NeuronExecution_setBoostHint");
    auto eFlush  = (int(*)(NeuronExecution*, uint8_t))dlsym(nlib, "NeuronExecution_setCacheFlushHint");
    auto eSetIn  = (int(*)(NeuronExecution*, int32_t, const NeuronOperandType*, const NeuronMemory*, size_t, size_t))dlsym(nlib, "NeuronExecution_setInputFromMemory");
    auto eSetOut = (int(*)(NeuronExecution*, int32_t, const NeuronOperandType*, const NeuronMemory*, size_t, size_t))dlsym(nlib, "NeuronExecution_setOutputFromMemory");
    auto eRun    = (int(*)(NeuronExecution*))dlsym(nlib, "NeuronExecution_compute");
    auto memAHB  = (int(*)(const AHardwareBuffer*, NeuronMemory**))dlsym(nlib, "NeuronMemory_createFromAHardwareBuffer");
    auto memFree = (void(*)(NeuronMemory*))dlsym(nlib, "NeuronMemory_free");

    if (!getDC || !getD || !dName || !mNew || !cNew || !eNew || !eRun || !memAHB) {
        std::fprintf(stderr, "[mcmtfg_npud] Missing Neuron symbols\n");
        return 5;
    }

    FgModelSpec spec;
    if (!FgModelSpec::loadFromFile(modelPath, spec)) {
        std::fprintf(stderr, "[mcmtfg_npud] Failed to load model: %s\n", modelPath);
        return 6;
    }

    uint32_t dc = 0;
    getDC(&dc);
    NeuronDevice* mdla = nullptr;
    for (uint32_t i = 0; i < dc; ++i) {
        NeuronDevice* d = nullptr;
        const char* nm = "";
        if (getD(i, &d) == 0 && dName(d, &nm) == 0 && nm && std::strcmp(nm, "mtk-mdla") == 0) {
            mdla = d;
            break;
        }
    }
    if (!mdla) {
        std::fprintf(stderr, "[mcmtfg_npud] mtk-mdla device not found\n");
        return 7;
    }

    NeuronModel* mod = nullptr;
    if (mNew(&mod) != 0 || !mod) return 8;
    uint32_t nxt = 0;
    auto addT = [&](uint32_t h, uint32_t w, uint32_t c) {
        uint32_t dm[4] = {1u, h, w, c};
        NeuronOperandType t{8, 4, dm, 0.0f, 0};
        mAddO(mod, &t);
        return nxt++;
    };
    auto addS = [&](int32_t v) {
        NeuronOperandType t{1, 0, nullptr, 0.0f, 0};
        mAddO(mod, &t);
        uint32_t idx = nxt++;
        mSetV(mod, static_cast<int32_t>(idx), &v, sizeof(v));
        return idx;
    };

    uint32_t inIdx = addT(spec.inH, spec.inW, spec.inC);
    uint32_t cur = inIdx;
    std::vector<uint32_t> tOp(spec.ops.size() + 1, 0);
    std::vector<uint32_t> tCh(spec.ops.size() + 1, 0);
    tOp[0] = inIdx;
    tCh[0] = spec.inC;

    for (size_t i = 0; i < spec.ops.size(); ++i) {
        const auto& op = spec.ops[i];
        const auto& d = op.desc;
        uint32_t oi = 0;
        if (d.opType == FG_OP_CONV2D) {
            uint32_t fd[4] = {d.outC, d.p0, d.p0, tCh[d.in0]};
            NeuronOperandType ft{8, 4, fd, 0.0f, 0};
            mAddO(mod, &ft);
            uint32_t fi = nxt++;
            mSetV(mod, static_cast<int32_t>(fi), op.weightsFp16.data(), op.weightsFp16.size() * 2);
            uint32_t bd[1] = {d.outC};
            NeuronOperandType bt{8, 1, bd, 0.0f, 0};
            mAddO(mod, &bt);
            uint32_t bi = nxt++;
            mSetV(mod, static_cast<int32_t>(bi), op.biasFp16.data(), op.biasFp16.size() * 2);
            uint32_t p = addS(d.p2), sw = addS(d.p1), sh = addS(d.p1), fz = addS(d.p3);
            oi = addT(d.outH, d.outW, d.outC);
            uint32_t ins[7] = {tOp[d.in0], fi, bi, p, sw, sh, fz};
            mAddOp(mod, 3, 7, ins, 1, &oi);
        } else if (d.opType == FG_OP_PRELU) {
            uint32_t ad[1] = {d.outC};
            NeuronOperandType at{8, 1, ad, 0.0f, 0};
            mAddO(mod, &at);
            uint32_t ai = nxt++;
            mSetV(mod, static_cast<int32_t>(ai), op.weightsFp16.data(), op.weightsFp16.size() * 2);
            oi = addT(d.outH, d.outW, d.outC);
            uint32_t ins[2] = {tOp[d.in0], ai};
            mAddOp(mod, 71, 2, ins, 1, &oi);
        } else if (d.opType == FG_OP_ADD) {
            uint32_t fz = addS(d.p3);
            oi = addT(d.outH, d.outW, d.outC);
            uint32_t ins[3] = {tOp[d.in0], tOp[d.in1], fz};
            mAddOp(mod, 0, 3, ins, 1, &oi);
        } else if (d.opType == FG_OP_D2S) {
            uint32_t blk = addS(d.p0);
            oi = addT(d.outH, d.outW, d.outC);
            uint32_t ins[2] = {tOp[d.in0], blk};
            mAddOp(mod, 5, 2, ins, 1, &oi);
        } else if (d.opType == FG_OP_CONCAT) {
            uint32_t ax = addS(d.p0);
            oi = addT(d.outH, d.outW, d.outC);
            uint32_t ins[3] = {tOp[d.in0], tOp[d.in1], ax};
            mAddOp(mod, 2, 3, ins, 1, &oi);
        }
        tOp[i + 1] = oi;
        tCh[i + 1] = d.outC;
        cur = oi;
    }

    if (mIO(mod, 1, &inIdx, 1, &cur) != 0 || mFin(mod) != 0) return 9;

    NeuronCompilation* comp = nullptr;
    if (cNew(mod, &mdla, 1, &comp) != 0 || !comp) return 10;
    if (cPref) cPref(comp, 2);   // SUSTAINED_SPEED
    if (cPrio) cPrio(comp, 110); // HIGH
    if (cFin(comp) != 0) return 11;

    size_t lowBytes  = size_t(spec.inW) * spec.inH * spec.inC * 2;
    size_t flowBytes = size_t(spec.outW) * spec.outH * spec.outC * 2;
    size_t lowPad = 0, flowPad = 0;
    if (cInP)  cInP(comp, 0, &lowPad);
    if (cOutP) cOutP(comp, 0, &flowPad);
    size_t lowAlloc  = std::max(lowBytes, lowPad);
    size_t flowAlloc = std::max(flowBytes, flowPad);

    // Single NeuronExecution* rebound per slot (avoids MTK NeuronCompilation shared-binding clobber)
    NeuronExecution* exec = nullptr;
    if (eNew(comp, &exec) != 0 || !exec) return 12;
    if (eBoost) eBoost(exec, 100);
    if (eFlush) eFlush(exec, 1);

    int fd = connectAbstract(sockName);
    if (fd < 0) {
        std::fprintf(stderr, "[mcmtfg_npud] Failed to connect to @%s\n", sockName);
        return 13;
    }

    mcmtfg::HelloMsg hello{
        mcmtfg::IPC_MAGIC,
        spec.inW, spec.inH,
        spec.outW, spec.outH,
        static_cast<uint32_t>(lowAlloc),
        static_cast<uint32_t>(flowAlloc)
    };
    if (!mcmtfg::sendAll(fd, &hello, sizeof(hello))) {
        close(fd);
        return 14;
    }

    SlotState slots[mcmtfg::MAX_NPU_SLOTS]{};
    auto freeSlot = [&](uint32_t idx) {
        if (idx >= mcmtfg::MAX_NPU_SLOTS) return;
        auto& s = slots[idx];
        if (memFree) {
            if (s.inMem)  memFree(s.inMem);
            if (s.outMem) memFree(s.outMem);
        }
        if (s.lowAhb)  aRel(s.lowAhb);
        if (s.flowAhb) aRel(s.flowAhb);
        s = {};
    };

    mcmtfg::ReqMsg req{};
    while (mcmtfg::recvAll(fd, &req, sizeof(req))) {
        mcmtfg::RepMsg rep{0, 0, 0.0f};
        if (req.op == mcmtfg::OP_REG_SLOT) {
            AHardwareBuffer *lo = nullptr, *fl = nullptr;
            int r1 = aRecv(fd, &lo);
            int r2 = aRecv(fd, &fl);
            if (r1 != 0 || r2 != 0 || !lo || !fl || req.slot >= mcmtfg::MAX_NPU_SLOTS) {
                if (lo) aRel(lo);
                if (fl) aRel(fl);
                rep.status = -1;
            } else {
                freeSlot(req.slot);
                auto& s = slots[req.slot];
                s.lowAhb = lo;
                s.flowAhb = fl;
                if (memAHB(lo, &s.inMem) != 0 || !s.inMem ||
                    memAHB(fl, &s.outMem) != 0 || !s.outMem) {
                    freeSlot(req.slot);
                    rep.status = -2;
                } else {
                    s.ready = true;
                }
            }
            if (!mcmtfg::sendAll(fd, &rep, sizeof(rep))) break;
        } else if (req.op == mcmtfg::OP_RUN_SLOT) {
            if (req.slot >= mcmtfg::MAX_NPU_SLOTS || !slots[req.slot].ready) {
                rep.status = -3;
            } else {
                auto& s = slots[req.slot];
                auto t0 = std::chrono::steady_clock::now();
                int rcIn  = eSetIn(exec, 0, nullptr, s.inMem, 0, lowAlloc);
                int rcOut = eSetOut(exec, 0, nullptr, s.outMem, 0, flowAlloc);
                int rcRun = (rcIn == 0 && rcOut == 0) ? eRun(exec) : -4;
                auto t1 = std::chrono::steady_clock::now();
                rep.status = rcRun;
                rep.npuMs  = static_cast<float>(std::chrono::duration<double, std::milli>(t1 - t0).count());
            }
            if (!mcmtfg::sendAll(fd, &rep, sizeof(rep))) break;
        } else if (req.op == mcmtfg::OP_FREE_SLOT) {
            freeSlot(req.slot);
            if (!mcmtfg::sendAll(fd, &rep, sizeof(rep))) break;
        } else if (req.op == mcmtfg::OP_SHUTDOWN) {
            mcmtfg::sendAll(fd, &rep, sizeof(rep));
            break;
        }
    }

    for (uint32_t i = 0; i < mcmtfg::MAX_NPU_SLOTS; ++i) freeSlot(i);
    close(fd);
    if (eFree) eFree(exec);
    if (cFree) cFree(comp);
    if (mFree) mFree(mod);
    return 0;
}
