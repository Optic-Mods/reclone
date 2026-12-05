#include "NativeLoadHook.h"

#include <unistd.h>

#include <string>

#include "HookEngine.h"
#include "Log.h"

namespace reclone {
namespace {

jstring (*orig_nativeLoad)(JNIEnv *, jobject, jstring, jobject, jstring) = nullptr;
std::string g_guestLibDir;

std::string readString(JNIEnv *env, jstring value) {
    if (value == nullptr) {
        return std::string();
    }
    const char *chars = env->GetStringUTFChars(value, nullptr);
    std::string result = chars != nullptr ? std::string(chars) : std::string();
    if (chars != nullptr) {
        env->ReleaseStringUTFChars(value, chars);
    }
    return result;
}

bool fileExists(const std::string &path) {
    return access(path.c_str(), F_OK) == 0;
}

jstring hooked_nativeLoad(JNIEnv *env,
                          jobject runtime,
                          jstring filename,
                          jobject classLoader,
                          jstring librarySearchPath) {
    if (orig_nativeLoad == nullptr) {
        return nullptr;
    }
    if (filename == nullptr || g_guestLibDir.empty()) {
        return orig_nativeLoad(env, runtime, filename, classLoader, librarySearchPath);
    }

    const std::string library = readString(env, filename);
    if (library.empty() || library.find('/') != std::string::npos) {
        // Already an absolute path: the guest resolved it itself, do not second-guess it.
        return orig_nativeLoad(env, runtime, filename, classLoader, librarySearchPath);
    }

    const std::string directPath = g_guestLibDir + "/" + library;
    const std::string prefixedPath = g_guestLibDir + "/lib" + library + ".so";
    if (!fileExists(directPath) && !fileExists(prefixedPath)) {
        // Not ours: let the runtime produce its normal, accurate error message.
        return orig_nativeLoad(env, runtime, filename, classLoader, librarySearchPath);
    }

    std::string merged = g_guestLibDir;
    const std::string existing = readString(env, librarySearchPath);
    if (!existing.empty()) {
        merged += ":";
        merged += existing;
    }

    jstring mergedPath = env->NewStringUTF(merged.c_str());
    if (mergedPath == nullptr) {
        return orig_nativeLoad(env, runtime, filename, classLoader, librarySearchPath);
    }
    jstring result = orig_nativeLoad(env, runtime, filename, classLoader, mergedPath);
    env->DeleteLocalRef(mergedPath);
    return result;
}

}  // namespace

int installNativeLoadHook(const char *guestLibDir) {
    if (guestLibDir != nullptr) {
        g_guestLibDir = guestLibDir;
    }
    if (g_guestLibDir.empty()) {
        LOGW("nativeLoad: no guest lib dir configured");
        return 0;
    }

    static const char *kCandidates[] = {
            "_ZN3artL18Runtime_nativeLoadEP7_JNIEnvP7_jobjectP8_jstringP7_jobjectS6_",
            "Runtime_nativeLoad",
            nullptr,
    };

    void *target = nullptr;
    for (int i = 0; kCandidates[i] != nullptr && target == nullptr; ++i) {
        // findElfSymbol now uses SandHook's ElfImg (Bcore's mechanism), never Dobby's resolver.
        target = findElfSymbol("libart.so", kCandidates[i]);
        if (target == nullptr) {
            target = findGlobalSymbol(kCandidates[i]);
        }
    }
    if (target == nullptr) {
        LOGW("nativeLoad: Runtime_nativeLoad not found; guest .so loading stays unredirected");
        return 0;
    }

    bool hooked = hook(target,
                       reinterpret_cast<void *>(hooked_nativeLoad),
                       reinterpret_cast<void **>(&orig_nativeLoad));
    if (hooked) {
        LOGI("nativeLoad: redirecting guest libraries to %s", g_guestLibDir.c_str());
    }
    return hooked ? 1 : 0;
}

}  // namespace reclone
