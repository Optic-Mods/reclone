#pragma once

#include <jni.h>

namespace reclone {

/**
 * Redirects guest native library loading.
 *
 * The ActivityThread/Instrumentation hooks are Java-side, but a virtual package that ships .so
 * files still fails unless Runtime.nativeLoad is pointed at that package's extracted lib
 * directory. Without this the guest either cannot load its own native code or loads a library
 * with the same name from the host.
 *
 * @param guestLibDir absolute path to <virtual package root>/lib/<abi>
 * @return 1 when the hook is installed, 0 when it could not be (degraded, never fatal)
 */
int installNativeLoadHook(const char *guestLibDir);

}  // namespace reclone
