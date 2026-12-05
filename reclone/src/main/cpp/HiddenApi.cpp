#include "HiddenApi.h"

#include <dlfcn.h>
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
 * Bcore path: call ART's own JNI entry point directly, resolved through SandHook's ElfImg.
 * Bypasses the caller-domain check entirely because no Java frame is involved. ReClone tries the
 * JNI path first and reaches this only when that path is refused or unverifiable.
 */
bool applyThroughArtSymbol(JNIEnv *env) {
    // Exactly the three candidates Bcore searches in hidden_api.cpp, in the same order.
    static const char *kCandidates[] = {
            "_ZN3artL32VMRuntime_setHiddenApiExemptionsEP7_JNIEnvP7_jclassP13_jobjectArray",
            "_ZN3art9VMRuntime22setHiddenApiExemptionsEP7_JNIEnvP7_jclassP13_jobjectArray",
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

    // A symbol address from an ELF parser is only callable if it really points into libart's
    // mapping. A parser that hands back a file offset instead of a runtime address would turn the
    // call below into a jump to an unmapped page (SIGSEGV), with no log line to explain it.
    Dl_info info;
    if (dladdr(target, &info) == 0 || info.dli_fname == nullptr
            || strstr(info.dli_fname, "libart.so") == nullptr) {
        LOGW("hidden API: resolved entry point is not inside libart.so; refusing to call it");
        return false;
    }

    jobjectArray exemptions = buildWildcardArray(env);
    if (exemptions == nullptr) {
        return false;
    }

    // Bcore passes java/lang/String as the jclass argument to this entry point. Match it exactly:
    // the hidden-API exemption list is keyed on the array's element type, not on VMRuntime.
    jclass stringClass = env->FindClass("java/lang/String");
    if (stringClass == nullptr) {
        env->ExceptionClear();
        env->DeleteLocalRef(exemptions);
        return false;
    }

    // Last breadcrumb before entering ART: if a release crashes in the entry point itself, the
    // Debug tab shows this line rather than stopping at "native log sink attached".
    LOGI("hidden API: invoking ART entry point");
    auto apply = reinterpret_cast<void (*)(JNIEnv *, jclass, jobjectArray)>(target);
    apply(env, stringClass, exemptions);
    env->DeleteLocalRef(stringClass);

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
 * JNI path: invoke VMRuntime.setHiddenApiExemptions through JNI. The caller is a native method, so
 * this needs no ELF parsing and no call into a release-specific ART entry point. Tried first for
 * that reason; the direct ART call remains as a fallback for builds that refuse this invocation.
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
        LOGW("hidden API: JNI path was refused");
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

    // Try JNI first. It needs no Dobby ELF resolution and no call into a release-specific ART
    // entry point, which is exactly where a guest could die before writing a single breadcrumb.
    LOGI("hidden API: applying exemption via JNI on API %d", apiLevel);
    bool applied = applyThroughJni(env);
    const bool jniApplied = applied;
    if (applied && exemptionsContainWildcard(env)) {
        g_status = HIDDEN_API_OK;
        LOGI("hidden API: exemption applied and verified via JNI on API %d", apiLevel);
        return g_status;
    }

    // The JNI call can be refused or silently ignored on some builds. Only then resolve the ART
    // entry point; its address is validated before the call in applyThroughArtSymbol().
    LOGI("hidden API: trying the ART entry point on API %d", apiLevel);
    applied = applyThroughArtSymbol(env);
    if (!applied) {
        if (jniApplied) {
            LOGW("hidden API: JNI call succeeded but could not be verified on API %d", apiLevel);
            g_status = HIDDEN_API_PARTIAL;
            return g_status;
        }
        LOGE("hidden API: all exemption paths failed on API %d", apiLevel);
        g_status = HIDDEN_API_UNAVAILABLE;
        return g_status;
    }

    g_status = exemptionsContainWildcard(env) ? HIDDEN_API_OK : HIDDEN_API_PARTIAL;
    if (g_status == HIDDEN_API_OK) {
        LOGI("hidden API: exemption applied and verified via ART on API %d", apiLevel);
    } else {
        LOGW("hidden API: exemption call succeeded but could not be verified on API %d", apiLevel);
    }
    return g_status;
}

int hiddenApiStatus() { return g_status; }

}  // namespace reclone
