#pragma once

#include <android/log.h>

#define RECLONE_LOG_TAG "ReCloneNative"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, RECLONE_LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, RECLONE_LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, RECLONE_LOG_TAG, __VA_ARGS__)
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, RECLONE_LOG_TAG, __VA_ARGS__)
