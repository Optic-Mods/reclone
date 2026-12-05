#include "NativeLog.h"

#include <android/log.h>

#include <atomic>
#include <cstdarg>
#include <cstdio>
#include <string>

namespace reclone {
namespace {

constexpr const char *kDefaultTag = "ReCloneNative";
constexpr const char *kSinkMethod = "onNativeLog";
constexpr const char *kSinkSignature = "(ILjava/lang/String;Ljava/lang/String;)V";

JavaVM *gVm = nullptr;
jclass gSinkClass = nullptr;
jmethodID gSinkMethod = nullptr;

/**
 * Guards against a sink that logs while handling a line.
 *
 * The Java sink (`NativeLog.onNativeLog`) forwards to `Log`, which mirrors every line to logcat
 * but does not call back into native code today. If that ever changes, this flag turns a potential
 * infinite loop into one dropped line instead of a hang.
 */
std::atomic<bool> gInSink{false};

std::string formatArgs(const char *format, va_list args) {
    char buffer[1024];
    va_list copy;
    va_copy(copy, args);
    const int written = vsnprintf(buffer, sizeof(buffer), format, copy);
    va_end(copy);
    if (written <= 0) {
        return std::string();
    }
    if (static_cast<size_t>(written) < sizeof(buffer)) {
        return std::string(buffer, static_cast<size_t>(written));
    }
    // The message did not fit: render it again at its real size rather than truncating a stack
    // trace or a path, which is exactly the part that makes a native line useful.
    std::string exact;
    exact.resize(static_cast<size_t>(written) + 1);
    vsnprintf(&exact[0], exact.size(), format, args);
    exact.resize(static_cast<size_t>(written));
    return exact;
}

}  // namespace

bool attachLogSink(JNIEnv *env, jclass sinkClass) {
    if (env == nullptr || sinkClass == nullptr) {
        return false;
    }
    if (gVm == nullptr && env->GetJavaVM(&gVm) != JNI_OK) {
        gVm = nullptr;
        return false;
    }
    jmethodID method = env->GetStaticMethodID(sinkClass, kSinkMethod, kSinkSignature);
    if (method == nullptr) {
        // Wrong signature or missing method: clear it so the caller's next JNI call is clean.
        env->ExceptionClear();
        return false;
    }
    jclass global = static_cast<jclass>(env->NewGlobalRef(sinkClass));
    if (global == nullptr) {
        env->ExceptionClear();
        return false;
    }
    jclass previous = gSinkClass;
    gSinkClass = global;
    gSinkMethod = method;
    if (previous != nullptr) {
        env->DeleteGlobalRef(previous);
    }
    return true;
}

bool logSinkAttached() { return gSinkMethod != nullptr && gSinkClass != nullptr; }

void logLine(int priority, const char *tag, const char *format, ...) {
    const char *safeTag = tag != nullptr ? tag : kDefaultTag;
    if (format == nullptr) {
        return;
    }

    va_list args;
    va_start(args, format);
    const std::string message = formatArgs(format, args);
    va_end(args);

    // logcat stays the primary sink: behaviour is unchanged for anyone with adb attached.
    __android_log_write(priority, safeTag, message.c_str());

    jmethodID method = gSinkMethod;
    jclass sinkClass = gSinkClass;
    JavaVM *vm = gVm;
    if (method == nullptr || sinkClass == nullptr || vm == nullptr) {
        return;
    }
    if (gInSink.exchange(true)) {
        return;
    }

    JNIEnv *env = nullptr;
    bool attached = false;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_EDETACHED) {
        // Native threads (IO hook trampolines, Dobby callbacks) are not attached by default.
        if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
            gInSink.store(false);
            return;
        }
        attached = true;
    }
    if (env != nullptr) {
        jstring jtag = env->NewStringUTF(safeTag);
        jstring jmessage = env->NewStringUTF(message.c_str());
        if (jtag != nullptr && jmessage != nullptr) {
            env->CallStaticVoidMethod(sinkClass, method, static_cast<jint>(priority), jtag, jmessage);
        }
        // A failure inside the sink must never propagate out of a log call.
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        if (jtag != nullptr) {
            env->DeleteLocalRef(jtag);
        }
        if (jmessage != nullptr) {
            env->DeleteLocalRef(jmessage);
        }
    }
    if (attached) {
        vm->DetachCurrentThread();
    }
    gInSink.store(false);
}

}  // namespace reclone
