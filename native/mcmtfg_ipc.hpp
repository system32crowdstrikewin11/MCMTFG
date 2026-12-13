#pragma once
#include <cstdint>
#include <errno.h>
#include <sys/socket.h>
#include <unistd.h>

namespace mcmtfg {

constexpr uint32_t IPC_MAGIC     = 0x4D434647u; // "MCFG"
constexpr uint32_t MAX_NPU_SLOTS = 16u;

enum OpCode : uint32_t {
    OP_REG_SLOT  = 1u,
    OP_RUN_SLOT  = 2u,
    OP_FREE_SLOT = 3u,
    OP_SHUTDOWN  = 4u,
};

struct HelloMsg {
    uint32_t magic;
    uint32_t lowW;
    uint32_t lowH;
    uint32_t flowW;
    uint32_t flowH;
    uint32_t lowAllocBytes;
    uint32_t flowAllocBytes;
};

struct ReqMsg {
    uint32_t op;
    uint32_t slot;
    uint32_t flags;
    uint32_t reserved;
};

struct RepMsg {
    int32_t  status; // 0 = OK
    uint32_t reserved;
    float    npuMs;
};

inline bool sendAll(int fd, const void* buf, size_t len) {
    const uint8_t* p = static_cast<const uint8_t*>(buf);
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = send(fd, p + sent, len - sent, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

inline bool recvAll(int fd, void* buf, size_t len) {
    uint8_t* p = static_cast<uint8_t*>(buf);
    size_t got = 0;
    while (got < len) {
        ssize_t n = recv(fd, p + got, len - got, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        got += static_cast<size_t>(n);
    }
    return true;
}

} // namespace mcmtfg
