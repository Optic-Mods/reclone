#include "HiddenApi.h"

#include <sys/system_properties.h>

#include <cstdlib>
#include <cstring>
#include <string>

#include "HookEngine.h"
#include "Log.h"

namespace reclone {
namespace {

int g_status = HIDDEN_API_UNAVAILABLE;

int deviceApiLevel() {
    char value[PROP_VALUE_MAX] = {0};
    if (__system_property_get("ro.build.version.sdk", value) > 0) {
        return static_cast<int>(strtol(value, nullptr, 10));
    }
    return 0;
}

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

/**
 * Reads back the exemptions ART currently holds. This is the only trustworthy check: JNI method
 * lookups bypass hidden-API policy, so "I could call a hidden method" proves nothing, while the
 * stored exemption list proves the bypass was actually applied.
 */
bool exemptionsContainWildcard(JNIEnv *env) {
    jclass vmRuntimeClass = env->FindClass("dalvik/system/VMRuntime");
    if (vmRuntimeClass == nullptr) {
        env->ExceptionClear();
        return false;
    }

    jmethodID getRuntime = env->GetStaticMethodID(
            vmRuntimeClass, "getRuntime", "()Ldalvik/system/VMRuntime;");
    jmethodID getExemptions = env->GetMethodID(
            vmRuntimeClass, "getHiddenApiExemptions", "()[Ljava/lang/String;");

    bool applied = false;
    if (getRuntime != nullptr && getExemptions != nullptr) {
        jobject runtime = env->CallStaticObjectMethod(vmRuntimeClass, getRuntime);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        } else if (runtime != nullptr) {
            jobjectArray exemptions = static_cast<jobjectArray>(
                    env->CallObjectMethod(runtime, getExemptions));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            } else if (exemptions != nullptr) {
                jsize count = env->GetArrayLength(exemptions);
                for (jsize i = 0; i < count && !applied; ++i) {
                    jstring entry = static_cast<jstring>(env->GetObjectArrayElement(exemptions, i));
                    if (entry == nullptr) {
                        continue;
                    }
                    applied = toStdString(env, entry) == "L";
                    env->DeleteLocalRef(entry);
                }
                env->DeleteLocalRef(exemptions);
            }
            env->DeleteLocalRef(runtime);
        }
    } else {
        env->ExceptionClear();
    }

    env->DeleteLocalRef(vmRuntimeClass);
    return applied;
}

jobjectArray buildWildcardArray(JNIEnv *env) {
    jclass stringClass = env->FindClass("java/lang/String");
    if (stringClass == nullptr) {
        env->ExceptionClear();
        return nullptr;
    }
    jstring wildcard = env->NewStringUTF("L");
    if (wildcard == nullptr) {
        env->DeleteLocalRef(stringClass);
        return nullptr;
    }
    jobjectArray array = env->NewObjectArray(1, stringClass, wildcard);
    env->DeleteLocalRef(wildcard);
    env->DeleteLocalRef(stringClass);
    return array;
}

/**
 * Primary path: call ART's own JNI entry point directly. Bypasses the caller-domain check
 * entirely because no Java frame is involved.
 */
bool applyThroughArtSymbol(JNIEnv *env) {
    static const char *kCandidates[] = {
            "_ZN3artL32VMRuntime_setHiddenApiExemptionsEP7_JNIEnvP7_jclassP13_jobjectArray",
            "_ZN3art9VMRuntime22setHiddenApiExemptionsEP7_JNIEnvP7_jclassP13_jobjectArray",
            // Some builds export only the demangled name; BlackBox searches this form too.
            "art::VMRuntime::setHiddenApiExemptions(_JNIEnv*, _jclass*, _jobjectArray*)",
            nullptr,
    };

    void *target = nullptr;
    for (int i = 0; kCandidates[i] != nullptr && target == nullptr; ++i) {
        target = findElfSymbol("libart.so", kCandidates[i]);
        if (target != nullptr) {
            LOGI("hidden API: using %s", kCandidates[i]);
        }
    }
    if (target == nullptr) {
        LOGW("hidden API: no setHiddenApiExemptions symbol in libart.so");
        return false;
    }

    jobjectArray exemptions = buildWildcardArray(env);
    if (exemptions == nullptr) {
        return false;
    }

    // The second argument is the declaring class, not the String class used to build the array.
    // ART ignores it for this static entry point, but passing the wrong class here would be a
    // silent trap for any build where the resolved symbol is an instance method instead.
    jclass vmRuntimeClass = env->FindClass("dalvik/system/VMRuntime");
    if (vmRuntimeClass == nullptr) {
        env->ExceptionClear();
        env->DeleteLocalRef(exemptions);
        return false;
    }

    auto apply = reinterpret_cast<void (*)(JNIEnv *, jclass, jobjectArray)>(target);
    apply(env, vmRuntimeClass, exemptions);
    env->DeleteLocalRef(vmRuntimeClass);

    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        LOGW("hidden API: ART entry point raised, falling back");
        env->DeleteLocalRef(exemptions);
        return false;
    }
    env->DeleteLocalRef(exemptions);
    return true;
}

/**
 * Fallback: invoke VMRuntime.setHiddenApiExemptions through JNI. Works on releases where the
 * exported entry point is gone; the caller here is native, so policy treats it as trusted on
 * most builds.
 */
bool applyThroughJni(JNIEnv *env) {
    jclass vmRuntimeClass = env->FindClass("dalvik/system/VMRuntime");
    if (vmRuntimeClass == nullptr) {
        env->ExceptionClear();
        return false;
    }
    jmethodID getRuntime = env->GetStaticMethodID(
            vmRuntimeClass, "getRuntime", "()Ldalvik/system/VMRuntime;");
    jmethodID setExemptions = env->GetMethodID(
            vmRuntimeClass, "setHiddenApiExemptions", "([Ljava/lang/String;)V");
    if (getRuntime == nullptr || setExemptions == nullptr) {
        env->ExceptionClear();
        env->DeleteLocalRef(vmRuntimeClass);
        return false;
    }

    jobject runtime = env->CallStaticObjectMethod(vmRuntimeClass, getRuntime);
    if (env->ExceptionCheck() || runtime == nullptr) {
        env->ExceptionClear();
        env->DeleteLocalRef(vmRuntimeClass);
        return false;
    }

    jobjectArray exemptions = buildWildcardArray(env);
    if (exemptions == nullptr) {
        env->DeleteLocalRef(runtime);
        env->DeleteLocalRef(vmRuntimeClass);
        return false;
    }

    env->CallVoidMethod(runtime, setExemptions, exemptions);
    env->DeleteLocalRef(exemptions);

    // A refusal used to be reported as success, which is how this path could "work" and still
    // leave the process restricted. Treat the thrown exception as the failure it is.
    bool refused = env->ExceptionCheck();
    if (refused) {
        env->ExceptionClear();
        LOGW("hidden API: JNI fallback was refused");
    }

    env->DeleteLocalRef(runtime);
    env->DeleteLocalRef(vmRuntimeClass);
    return !refused;
}

}  // namespace

int disableHiddenApiRestrictions(JNIEnv *env) {
    if (g_status == HIDDEN_API_OK) {
        return g_status;
    }
    if (env == nullptr) {
        return HIDDEN_API_UNAVAILABLE;
    }

    const int apiLevel = deviceApiLevel();
    if (apiLevel > 0 && apiLevel < 28) {
        // Hidden-API enforcement starts at P; nothing to lift.
        LOGI("hidden API: API %d needs no exemption", apiLevel);
        g_status = HIDDEN_API_OK;
        return g_status;
    }

    bool applied = applyThroughArtSymbol(env);
    if (!applied) {
        applied = applyThroughJni(env);
    }

    if (!applied) {
        LOGE("hidden API: all exemption paths failed on API %d", apiLevel);
        g_status = HIDDEN_API_UNAVAILABLE;
        return g_status;
    }

    g_status = exemptionsContainWildcard(env) ? HIDDEN_API_OK : HIDDEN_API_PARTIAL;
    if (g_status == HIDDEN_API_OK) {
        LOGI("hidden API: exemption applied and verified on API %d", apiLevel);
    } else {
        LOGW("hidden API: exemption call succeeded but could not be verified on API %d", apiLevel);
    }
    return g_status;
}

int hiddenApiStatus() { return g_status; }

}  // namespace reclone
