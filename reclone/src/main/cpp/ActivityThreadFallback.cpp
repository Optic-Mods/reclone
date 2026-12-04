#include "ActivityThreadFallback.h"

#include "HiddenApi.h"
#include "Log.h"

namespace reclone {
namespace {

/**
 * Writes one object field, clearing any pending exception.
 *
 * A failed field write must never leave a pending Java exception behind: the caller continues on
 * the Java path afterwards, and a stale exception would surface at an unrelated call site.
 */
bool setObjectField(JNIEnv *env, jobject target, jfieldID field, jobject value) {
    if (env == nullptr || target == nullptr || field == nullptr) {
        return false;
    }
    env->SetObjectField(target, field, value);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    return true;
}

}  // namespace

jint installActivityThreadFallback(JNIEnv *env,
                                   jobject activityThread,
                                   jobject handlerCallback,
                                   jobject instrumentation) {
    if (env == nullptr || activityThread == nullptr) {
        return 0;
    }

    // The exemption must be in place first: without it these GetFieldID calls are refused for
    // hidden members and the fallback would fail for exactly the reason it exists.
    if (hiddenApiStatus() != HIDDEN_API_OK) {
        disableHiddenApiRestrictions(env);
    }

    jint installed = 0;
    jclass activityThreadClass = env->GetObjectClass(activityThread);
    if (activityThreadClass == nullptr) {
        env->ExceptionClear();
        LOGE("ActivityThread fallback: no class for the instance");
        return 0;
    }

    if (handlerCallback != nullptr) {
        jfieldID handlerField =
                env->GetFieldID(activityThreadClass, "mH", "Landroid/os/Handler;");
        if (handlerField == nullptr) {
            env->ExceptionClear();
            LOGW("ActivityThread fallback: mH not accessible");
        } else {
            jobject handler = env->GetObjectField(activityThread, handlerField);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                handler = nullptr;
            }
            if (handler != nullptr) {
                jclass handlerClass = env->GetObjectClass(handler);
                jfieldID callbackField = env->GetFieldID(
                        handlerClass, "mCallback", "Landroid/os/Handler$Callback;");
                if (callbackField == nullptr) {
                    env->ExceptionClear();
                    LOGW("ActivityThread fallback: Handler.mCallback not accessible");
                } else if (setObjectField(env, handler, callbackField, handlerCallback)) {
                    installed |= kActivityThreadCallbackInstalled;
                }
                if (handlerClass != nullptr) {
                    env->DeleteLocalRef(handlerClass);
                }
                env->DeleteLocalRef(handler);
            }
        }
    }

    if (instrumentation != nullptr) {
        jfieldID instrumentationField = env->GetFieldID(
                activityThreadClass, "mInstrumentation", "Landroid/app/Instrumentation;");
        if (instrumentationField == nullptr) {
            env->ExceptionClear();
            LOGW("ActivityThread fallback: mInstrumentation not accessible");
        } else if (setObjectField(env, activityThread, instrumentationField, instrumentation)) {
            installed |= kActivityThreadInstrumentationInstalled;
        }
    }

    env->DeleteLocalRef(activityThreadClass);
    LOGI("ActivityThread fallback installed (mask %d)", static_cast<int>(installed));
    return installed;
}

}  // namespace reclone
