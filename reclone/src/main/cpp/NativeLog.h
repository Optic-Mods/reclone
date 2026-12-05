#pragma once

#include <jni.h>

namespace reclone {

/**
 * Routes native log lines into the app's in-memory debug stream.
 *
 * <p>{@code __android_log_print} only reaches logcat, which the Debug tab cannot read, so every
 * native message used to be invisible unless the user had adb attached. Attaching a sink makes the
 * C++ side a first-class producer on the same channel as the Java and guest lines.
 *
 * <p>The sink is optional by design: when it cannot be attached (library loaded outside Android,
 * sink class missing, no JavaVM) logging falls back to logcat alone rather than failing.
 *
 * @param env       caller's JNIEnv
 * @param sinkClass class with {@code static void onNativeLog(int, String, String)}
 * @return true when the sink was attached
 */
bool attachLogSink(JNIEnv *env, jclass sinkClass);

/** True once a sink is attached; exported for {@code NativeCore} status reporting. */
bool logSinkAttached();

/**
 * Writes one line to logcat and, when attached, to the Java sink.
 *
 * <p>printf-style. Safe from any thread (attaches as needed) and never throws or recurses: a
 * re-entrant call from inside the sink is dropped instead of looping.
 */
void logLine(int priority, const char *tag, const char *format, ...);

}  // namespace reclone
