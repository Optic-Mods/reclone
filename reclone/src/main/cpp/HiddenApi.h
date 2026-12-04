#pragma once

#include <jni.h>

namespace reclone {

/**
 * Outcome of the hidden-API exemption attempt.
 *
 * PARTIAL means the call returned without error but the exemption could not be confirmed by
 * reading it back; the engine keeps working but treats hidden reflection as unreliable.
 */
enum HiddenApiStatus {
    HIDDEN_API_OK = 0,
    HIDDEN_API_PARTIAL = 1,
    HIDDEN_API_UNAVAILABLE = 2,
};

/**
 * Lifts ART's hidden-API restrictions for this process.
 *
 * Must be called from native code: the runtime enforces hidden-API policy against the caller's
 * domain, and a Java caller is always in the "application" domain. Called through JNI, the
 * platform entry point is reachable and the exemption applies to the whole process.
 *
 * Safe to call more than once; the first successful attempt wins.
 */
int disableHiddenApiRestrictions(JNIEnv *env);

/** Last known status, without attempting anything. */
int hiddenApiStatus();

}  // namespace reclone
