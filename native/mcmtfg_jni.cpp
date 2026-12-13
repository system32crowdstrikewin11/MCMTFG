#include <jni.h>
#include <cstddef>
#include <cstdio>
#include <cstring>
#include <string>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

static bool tryConnectAbstract(const char* name) {
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) return false;
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    std::strncpy(addr.sun_path + 1, name, sizeof(addr.sun_path) - 2);
    socklen_t len = static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + 1 + std::strlen(name));
    bool ok = (connect(fd, reinterpret_cast<sockaddr*>(&addr), len) == 0);
    close(fd);
    return ok;
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_mcmtfg_npu_FgMtkNpuBridge_nativeProbeDaemon(JNIEnv* env, jclass) {
    const char* candidates[] = { "fgmtk_npu", "fgmtk_daemon", "fgmtkd" };
    for (const char* name : candidates) {
        if (tryConnectAbstract(name)) {
            std::string msg = std::string("ONLINE (@") + name + ")";
            return env->NewStringUTF(msg.c_str());
        }
    }
    return env->NewStringUTF("OFFLINE (pure-GPU depth-reprojection fallback)");
}
