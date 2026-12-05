#include "HookEngine.h"

#include <dlfcn.h>

#include <cstring>
#include <mutex>
#include <vector>

#include "Log.h"
#include "dobby.h"
#include "third_party/sandhook/elf_util.h"
#include "third_party/xdl/xdl.h"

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

    // Bcore resolves symbols in already-loaded libraries through xdl, which can see libraries in
    // namespaces the linker hides from dlsym. XDL_DEFAULT does not force a load.
    void *handle = xdl_open(libraryName, XDL_DEFAULT);
    if (handle != nullptr) {
        void *symbol = xdl_sym(handle, symbolName, nullptr);
        xdl_close(handle);
        if (symbol != nullptr) {
            LOGD("findSymbol: %s at %p in %s (xdl)", symbolName, symbol, libraryName);
            return symbol;
        }
    }

    // Fallback for libraries xdl cannot open. RTLD_NOLOAD keeps a typo from pulling a new copy
    // into the process; the address must belong to the mapping we are already running.
    handle = dlopen(libraryName, RTLD_NOW | RTLD_NOLOAD);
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

void *findElfSymbol(const char *libraryName, const char *symbolName) {
    if (libraryName == nullptr || symbolName == nullptr) {
        return nullptr;
    }
    // Breadcrumb before touching the ELF parser: a native crash during resolution otherwise
    // leaves no trace after the log sink line in the Debug tab.
    LOGD("findElfSymbol: resolving %s in %s", symbolName, libraryName);

    // Exact Bcore mechanism: SandHook's ElfImg reads /proc/self/maps for the module base and
    // parses the on-disk ELF with an explicit load bias. This replaces DobbySymbolResolver,
    // whose address could not be trusted and crashed the guest on first use.
    SandHook::ElfImg image(libraryName);
    if (!image.isValid()) {
        LOGW("findElfSymbol: %s is not mapped", libraryName);
        // libart must only ever come from ElfImg; every other library may fall back to xdl.
        if (strcmp(libraryName, "libart.so") != 0) {
            return findSymbol(libraryName, symbolName);
        }
        return nullptr;
    }

    ElfW(Addr) address = image.getSymbAddress(symbolName);
    if (address == 0) {
        LOGD("findElfSymbol: %s not found in %s", symbolName, libraryName);
        if (strcmp(libraryName, "libart.so") != 0) {
            return findSymbol(libraryName, symbolName);
        }
        return nullptr;
    }

    void *symbol = reinterpret_cast<void *>(address);
    LOGD("findElfSymbol: %s at %p in %s", symbolName, symbol, libraryName);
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
    void *target = findElfSymbol(libraryName, symbolName);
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
