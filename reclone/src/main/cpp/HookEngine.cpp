#include "HookEngine.h"

#include <dlfcn.h>

#include <mutex>
#include <vector>

#include "Log.h"
#include "dobby.h"

namespace reclone {
namespace {

struct HookRecord {
    void *target;
    void *replacement;
};

std::mutex g_hookMutex;
std::vector<HookRecord> g_hooks;

}  // namespace

void *findSymbol(const char *libraryName, const char *symbolName) {
    if (libraryName == nullptr || symbolName == nullptr) {
        return nullptr;
    }

    // RTLD_NOLOAD: only look at libraries that are already mapped into this process. Loading a
    // new copy would give us a symbol in the wrong address space for hooking purposes.
    void *handle = dlopen(libraryName, RTLD_NOW | RTLD_NOLOAD);
    if (handle == nullptr) {
        handle = dlopen(libraryName, RTLD_NOW);
        if (handle == nullptr) {
            LOGW("findSymbol: %s is not loaded (%s)", libraryName, dlerror());
            return nullptr;
        }
    }

    void *symbol = dlsym(handle, symbolName);
    if (symbol == nullptr) {
        LOGD("findSymbol: %s not found in %s", symbolName, libraryName);
    }
    return symbol;
}

void *findGlobalSymbol(const char *symbolName) {
    if (symbolName == nullptr) {
        return nullptr;
    }
    dlerror();
    void *symbol = dlsym(RTLD_DEFAULT, symbolName);
    if (symbol == nullptr) {
        LOGD("findGlobalSymbol: %s not found", symbolName);
    }
    return symbol;
}

bool hook(void *target, void *replacement, void **original) {
    if (target == nullptr || replacement == nullptr) {
        return false;
    }

    int result = DobbyHook(target, replacement, original);
    if (result != 0) {
        LOGE("DobbyHook failed for target %p (code %d)", target, result);
        return false;
    }

    {
        std::lock_guard<std::mutex> lock(g_hookMutex);
        g_hooks.push_back({target, replacement});
    }
    LOGI("Hooked %p -> %p", target, replacement);
    return true;
}

bool hookSymbol(const char *libraryName,
                const char *symbolName,
                void *replacement,
                void **original) {
    void *target = findSymbol(libraryName, symbolName);
    if (target == nullptr) {
        target = findGlobalSymbol(symbolName);
    }
    if (target == nullptr) {
        LOGW("hookSymbol: cannot resolve %s in %s", symbolName, libraryName);
        return false;
    }
    return hook(target, replacement, original);
}

int installedHookCount() {
    std::lock_guard<std::mutex> lock(g_hookMutex);
    return static_cast<int>(g_hooks.size());
}

}  // namespace reclone
