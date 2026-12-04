#pragma once

#include <jni.h>

namespace reclone {

/** Bit flags returned by {@link installActivityThreadFallback}. */
constexpr jint kActivityThreadCallbackInstalled = 1;
constexpr jint kActivityThreadInstrumentationInstalled = 2;

/**
 * Installs the ActivityThread hooks through JNI field writes.
 *
 * This is the fallback for the Java path. Java reflection on {@code ActivityThread.mH} and
 * {@code mInstrumentation} is subject to hidden-API policy, so on a hardened device those lookups
 * can fail even though the process runs normally. JNI lookups pass once the native hidden-API
 * exemption has been applied, which is why this installer lifts the restriction itself before it
 * touches any field.
 *
 * @param activityThread the object returned by ActivityThread.currentActivityThread()
 * @param handlerCallback Handler.Callback that rewrites proxy launches, or null
 * @param instrumentation guest Instrumentation to install, or null
 * @return bit mask of the components that were installed; 0 means the fallback failed too
 */
jint installActivityThreadFallback(JNIEnv *env,
                                   jobject activityThread,
                                   jobject handlerCallback,
                                   jobject instrumentation);

}  // namespace reclone
