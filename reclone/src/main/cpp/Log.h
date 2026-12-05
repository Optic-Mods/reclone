#pragma once

#include <android/log.h>

#include "NativeLog.h"

#define RECLONE_LOG_TAG "ReCloneNative"

// Every native line goes through reclone::logLine so it reaches logcat *and* the Debug tab.
// Calling __android_log_print directly would silently skip the in-memory stream, which is how
// native failures used to be invisible unless the user had adb attached.
#define LOGI(...) ::reclone::logLine(ANDROID_LOG_INFO, RECLONE_LOG_TAG, __VA_ARGS__)
#define LOGW(...) ::reclone::logLine(ANDROID_LOG_WARN, RECLONE_LOG_TAG, __VA_ARGS__)
#define LOGE(...) ::reclone::logLine(ANDROID_LOG_ERROR, RECLONE_LOG_TAG, __VA_ARGS__)
#define LOGD(...) ::reclone::logLine(ANDROID_LOG_DEBUG, RECLONE_LOG_TAG, __VA_ARGS__)
