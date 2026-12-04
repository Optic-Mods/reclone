#pragma once

namespace reclone {

/**
 * Resolves a symbol inside an already-loaded shared object.
 *
 * The library is opened with RTLD_NOLOAD first so that a typo cannot accidentally pull a new
 * library into the process; the handle is intentionally never closed because the returned
 * address must stay valid for the lifetime of the process.
 *
 * @return the symbol address, or nullptr when the library or symbol is unavailable.
 */
void *findSymbol(const char *libraryName, const char *symbolName);

/**
 * Resolves a symbol by parsing the library's ELF image, falling back to {@link #findSymbol}.
 *
 * <p>This is required for {@code libart.so}: it lives in a non-public linker namespace, so
 * {@code dlopen}/{@code dlsym} cannot reach it from an app process and return null even though
 * the library is mapped. Anything resolved through Dobby's ELF resolver works regardless.
 */
void *findElfSymbol(const char *libraryName, const char *symbolName);

/** Resolves a symbol from the global namespace (dlsym(RTLD_DEFAULT)). */
void *findGlobalSymbol(const char *symbolName);

/**
 * Installs an inline hook through Dobby.
 *
 * A failed hook is a degraded capability, never a fatal error: callers keep their unhooked
 * behaviour and report the loss instead of crashing the guest process.
 *
 * @param target      function to intercept
 * @param replacement function that will be called instead
 * @param original    receives a pointer that calls through to the original function
 */
bool hook(void *target, void *replacement, void **original);

/** Convenience wrapper: resolve @p symbolName in @p libraryName and hook it. */
bool hookSymbol(const char *libraryName,
                const char *symbolName,
                void *replacement,
                void **original);

/** Number of hooks currently installed, for status reporting. */
int installedHookCount();

}  // namespace reclone
