#include <jni.h>
#include <unistd.h>

#include <string>

#include "ActivityThreadFallback.h"
#include "HiddenApi.h"
#include "HookEngine.h"
#include "IOUniformer.h"
#include "Log.h"
#include "NativeLoadHook.h"

namespace {

constexpr const char *kNativeCoreClass = "io/reclone/engine/nativebridge/NativeCore";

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

jboolean nativeInit(JNIEnv *env, jclass clazz) {
    LOGI("native core initialised (pid %d)", static_cast<int>(getpid()));
    return JNI_TRUE;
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

jstring nativeVersion(JNIEnv *env, jclass clazz) {
    return env->NewStringUTF("reclone-native-1");
}

const JNINativeMethod kMethods[] = {
        {"nativeInit", "()Z", reinterpret_cast<void *>(nativeInit)},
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
        {"nativeVersion", "()Ljava/lang/String;", reinterpret_cast<void *>(nativeVersion)},
};

}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK || env == nullptr) {
        LOGE("JNI_OnLoad: no JNIEnv");
        return JNI_ERR;
    }

    // Do NOT lift hidden-API restrictions here. JNI_OnLoad runs inside System.loadLibrary, which
    // itself runs inside NativeCore's static initializer; calling ART's setHiddenApiExemptions from
    // this re-entrant position deadlocks (the thread is inside the loader with the class-init lock
    // held, and the ART entry point blocks waiting for the runtime to be serviceable again). The
    // observed symptom was a bootstrap that logged nothing more and then timed out.
    // The lift is the first action of GuestRuntime.bootstrap instead, where it is a normal JNI call.

    jclass nativeCore = env->FindClass(kNativeCoreClass);
    if (nativeCore == nullptr) {
        env->ExceptionClear();
        LOGE("JNI_OnLoad: %s is missing", kNativeCoreClass);
        return JNI_ERR;
    }

    jint registered = env->RegisterNatives(
            nativeCore, kMethods, static_cast<jint>(sizeof(kMethods) / sizeof(kMethods[0])));
    env->DeleteLocalRef(nativeCore);
    if (registered != JNI_OK) {
        env->ExceptionClear();
        LOGE("JNI_OnLoad: RegisterNatives failed (%d)", registered);
        return JNI_ERR;
    }

    LOGI("libreclone loaded");
    return JNI_VERSION_1_6;
}
