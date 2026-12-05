#include <jni.h>
#include <unistd.h>

#include <string>

#include "ActivityThreadFallback.h"
#include "HiddenApi.h"
#include "HookEngine.h"
#include "IOUniformer.h"
#include "Log.h"
#include "NativeLoadHook.h"
#include "NativeLog.h"

namespace {

std::string toStdString(JNIEnv *env, jstring value) {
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

jint nativeDisableHiddenApi(JNIEnv *env, jclass clazz) {
    return reclone::disableHiddenApiRestrictions(env);
}

jint nativeHiddenApiStatus(JNIEnv *env, jclass clazz) {
    return reclone::hiddenApiStatus();
}

void nativeAddIoRule(JNIEnv *env, jclass clazz, jstring from, jstring to) {
    const std::string fromPath = toStdString(env, from);
    const std::string toPath = toStdString(env, to);
    if (fromPath.empty() || toPath.empty()) {
        return;
    }
    reclone::ioAddRule(fromPath.c_str(), toPath.c_str());
}

void nativeAddIoWhitelist(JNIEnv *env, jclass clazz, jstring path) {
    const std::string entry = toStdString(env, path);
    if (entry.empty()) {
        return;
    }
    reclone::ioAddWhitelist(entry.c_str());
}

void nativeClearIoRules(JNIEnv *env, jclass clazz) { reclone::ioClearRules(); }

jint nativeIoRuleCount(JNIEnv *env, jclass clazz) { return reclone::ioRuleCount(); }

void nativeSetProcRedirects(JNIEnv *env, jclass clazz, jstring mapsPath, jstring cmdlinePath) {
    const std::string maps = toStdString(env, mapsPath);
    const std::string cmdline = toStdString(env, cmdlinePath);
    reclone::ioSetProcRedirects(maps.empty() ? nullptr : maps.c_str(),
                                cmdline.empty() ? nullptr : cmdline.c_str());
}

jint nativeInstallIoHooks(JNIEnv *env, jclass clazz) { return reclone::ioInstallHooks(); }

jint nativeInstallNativeLoadHook(JNIEnv *env, jclass clazz, jstring guestLibDir) {
    const std::string path = toStdString(env, guestLibDir);
    return reclone::installNativeLoadHook(path.empty() ? nullptr : path.c_str());
}

jint nativeInstalledHookCount(JNIEnv *env, jclass clazz) {
    return reclone::installedHookCount();
}

jint nativeInstallActivityThreadFallback(JNIEnv *env,
                                         jclass clazz,
                                         jobject activityThread,
                                         jobject handlerCallback,
                                         jobject instrumentation) {
    return reclone::installActivityThreadFallback(env, activityThread, handlerCallback,
                                                  instrumentation);
}

void nativeAttachLogSink(JNIEnv *env, jclass clazz, jclass sinkClass) {
    const bool attached = reclone::attachLogSink(env, sinkClass);
    // Reported through the regular macros on purpose: this single line proves, from the Java side,
    // whether the native stream is connected.
    LOGI("native log sink %s", attached ? "attached" : "unavailable");
}

jboolean nativeLogSinkAttached(JNIEnv *env, jclass clazz) {
    return reclone::logSinkAttached() ? JNI_TRUE : JNI_FALSE;
}

jstring nativeVersion(JNIEnv *env, jclass clazz) {
    return env->NewStringUTF("reclone-native-1");
}

// Name of the first method the last registration attempt could not bind, or nullptr when the whole
// table bound. Read back by nativeRegistrationError() so a degraded engine names the method instead
// of only reporting "registration failed".
const char *gFailedMethod = nullptr;
jint gFailedCount = 0;

const JNINativeMethod kMethods[] = {
        {"nativeDisableHiddenApi", "()I", reinterpret_cast<void *>(nativeDisableHiddenApi)},
        {"nativeHiddenApiStatus", "()I", reinterpret_cast<void *>(nativeHiddenApiStatus)},
        {"nativeAddIoRule", "(Ljava/lang/String;Ljava/lang/String;)V",
         reinterpret_cast<void *>(nativeAddIoRule)},
        {"nativeAddIoWhitelist", "(Ljava/lang/String;)V",
         reinterpret_cast<void *>(nativeAddIoWhitelist)},
        {"nativeClearIoRules", "()V", reinterpret_cast<void *>(nativeClearIoRules)},
        {"nativeIoRuleCount", "()I", reinterpret_cast<void *>(nativeIoRuleCount)},
        {"nativeSetProcRedirects", "(Ljava/lang/String;Ljava/lang/String;)V",
         reinterpret_cast<void *>(nativeSetProcRedirects)},
        {"nativeInstallIoHooks", "()I", reinterpret_cast<void *>(nativeInstallIoHooks)},
        {"nativeInstallNativeLoadHook", "(Ljava/lang/String;)I",
         reinterpret_cast<void *>(nativeInstallNativeLoadHook)},
        {"nativeInstalledHookCount", "()I", reinterpret_cast<void *>(nativeInstalledHookCount)},
        {"nativeInstallActivityThreadFallback",
         "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)I",
         reinterpret_cast<void *>(nativeInstallActivityThreadFallback)},
        {"nativeAttachLogSink", "(Ljava/lang/Class;)V",
         reinterpret_cast<void *>(nativeAttachLogSink)},
        {"nativeLogSinkAttached", "()Z", reinterpret_cast<void *>(nativeLogSinkAttached)},
        {"nativeVersion", "()Ljava/lang/String;", reinterpret_cast<void *>(nativeVersion)},
};

}  // namespace

// Registration entry point, bound by its conventional symbol name instead of from JNI_OnLoad.
//
// The reference implementation (reference/NewBlackbox/Bcore/src/main/cpp/BoxCore.cpp:143-175)
// resolves the class with env->FindClass from JNI_OnLoad and ignores the result of registration,
// so JNI_OnLoad always returns JNI_VERSION_1_6 and the library always loads: a failed lookup
// costs one capability, never the library. We returned JNI_ERR in that case, and ART answers
// JNI_ERR by rejecting the whole library:
//   UnsatisfiedLinkError: JNI_ERR returned from JNI_OnLoad in
//   .../base.apk!/lib/armeabi-v7a/libreclone.so
// One failed FindClass then took the hidden-API exemption, the libc IO hooks and the nativeLoad
// redirect down together, and the message named none of them.
//
// Binding from here is stricter than the reference's best-effort FindClass: ART resolves this
// symbol against the exact class that calls it, so there is no class-name string, no FindClass and
// no class-loader guesswork. Registration becomes an explicit Java call whose result NativeCore
// can report, instead of ART reporting an opaque JNI_ERR.
extern "C" JNIEXPORT jint JNICALL
Java_io_reclone_engine_nativebridge_NativeCore_nativeRegisterNatives(JNIEnv *env, jclass clazz) {
    if (env == nullptr || clazz == nullptr) {
        LOGE("nativeRegisterNatives: no JNIEnv or class");
        return JNI_ERR;
    }
    gFailedMethod = nullptr;
    gFailedCount = 0;
    const jint count = static_cast<jint>(sizeof(kMethods) / sizeof(kMethods[0]));
    // One method at a time. RegisterNatives is all-or-nothing: a single entry the release build
    // shrank away (an unused native method is removable even with -keepclasseswithmembernames,
    // which only preserves names) made the whole table fail, and the engine then ran in Java-only
    // mode on every launch — hidden-API exemption, libc IO hooks and the native activity-thread
    // hooks all silently gone at once. Registering individually makes the loss proportional to what
    // is actually missing, and names the culprit.
    for (jint index = 0; index < count; index++) {
        if (env->RegisterNatives(clazz, &kMethods[index], 1) == JNI_OK) {
            continue;
        }
        // RegisterNatives leaves a pending exception (normally NoSuchMethodError). It must not be
        // thrown out of a static initializer, so clear it and report the failure as a return code.
        env->ExceptionClear();
        if (gFailedMethod == nullptr) {
            gFailedMethod = kMethods[index].name;
        }
        gFailedCount++;
        LOGE("nativeRegisterNatives: %s (%s) could not be bound", kMethods[index].name,
             kMethods[index].signature);
    }
    if (gFailedCount > 0) {
        LOGE("nativeRegisterNatives: %d of %d methods not bound", static_cast<int>(gFailedCount),
             static_cast<int>(count));
    } else {
        LOGI("native methods registered (%d)", static_cast<int>(count));
    }
    return gFailedCount;
}

// Bound by its conventional symbol name like nativeRegisterNatives, so it stays callable even when
// the table above could not be bound at all.
extern "C" JNIEXPORT jstring JNICALL
Java_io_reclone_engine_nativebridge_NativeCore_nativeRegistrationError(JNIEnv *env, jclass clazz) {
    if (env == nullptr || gFailedMethod == nullptr) {
        return nullptr;
    }
    return env->NewStringUTF(gFailedMethod);
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK || env == nullptr) {
        // Returning an error here makes ART reject the library outright. No env means nothing can
        // be registered, but that is a per-capability failure, not a reason to lose the whole .so:
        // NativeCore reports it and the engine keeps running in Java-only mode.
        LOGE("JNI_OnLoad: no JNIEnv; native methods cannot be bound");
        return JNI_VERSION_1_6;
    }

    // Do NOT lift hidden-API restrictions here. JNI_OnLoad runs inside System.loadLibrary, which
    // itself runs inside NativeCore's static initializer; calling ART's setHiddenApiExemptions from
    // this re-entrant position deadlocks (the thread is inside the loader with the class-init lock
    // held, and the ART entry point blocks waiting for the runtime to be serviceable again). The
    // observed symptom was a bootstrap that logged nothing more and then timed out.
    // The lift is the first action of GuestRuntime.bootstrap instead, where it is a normal JNI call.

    // Do NOT resolve or register natives here either (see the note above
    // nativeRegisterNatives). JNI_OnLoad only has to accept the library.
    LOGI("libreclone loaded");
    return JNI_VERSION_1_6;
}
