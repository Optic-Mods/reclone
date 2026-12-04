#pragma once

#include <cstddef>

namespace reclone {

/**
 * Storage isolation.
 *
 * Guest processes share one Linux uid with the host, so a virtual package's files must be
 * redirected at the libc layer: java.io, SQLite, SharedPreferences, native fopen() and every NDK
 * library funnel through open/openat/stat/access, and patching only the Java layer would leave
 * every native consumer unisolated.
 *
 * Rules are prefix based, longest prefix wins, and are only applied to absolute paths. A path
 * that matches no rule is passed through untouched, so the host process keeps normal access.
 */

/** Adds a redirect: any path under @p from is rewritten to @p to. */
void ioAddRule(const char *from, const char *to);

/** Paths under @p path are never rewritten, even if a rule would match. */
void ioAddWhitelist(const char *path);

/** Drops all rules (used when a guest process tears down its runtime). */
void ioClearRules();

/** Number of registered rules, for status reporting. */
int ioRuleCount();

/** Redirects /proc/self/maps and /proc/self/cmdline to sanitised files (nullptr disables). */
void ioSetProcRedirects(const char *mapsPath, const char *cmdlinePath);

/**
 * Installs the libc hooks.
 *
 * @return number of functions successfully hooked. Zero means the process runs without storage
 *         isolation, which callers must report rather than hide.
 */
int ioInstallHooks();

/**
 * Applies the rule table to @p path.
 *
 * @param buffer scratch space owned by the caller (PATH_MAX is enough)
 * @return @p path when nothing matched, otherwise @p buffer holding the rewritten path
 */
const char *ioRedirect(const char *path, char *buffer, size_t bufferSize);

}  // namespace reclone
