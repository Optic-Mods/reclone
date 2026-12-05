#include "IOUniformer.h"

#include <dirent.h>
#include <fcntl.h>
#include <pthread.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/vfs.h>
#include <unistd.h>

#include <cerrno>
#include <climits>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "HookEngine.h"
#include "Log.h"

extern "C" int __statfs(const char *path, struct statfs *buf);

namespace reclone {
namespace {

struct Rule {
    std::string from;
    std::string to;
};

pthread_rwlock_t g_lock = PTHREAD_RWLOCK_INITIALIZER;
std::vector<Rule> g_rules;
std::vector<std::string> g_whitelist;
std::string g_procMapsTarget;
std::string g_procCmdlineTarget;

// Guards against re-entering the redirect logic from inside a hook (for example when the hook
// implementation itself, or the hooking backend, performs a file operation).
thread_local int g_redirectDepth = 0;

struct DepthGuard {
    DepthGuard() { ++g_redirectDepth; }
    ~DepthGuard() { --g_redirectDepth; }
};

bool isPrefixMatch(const std::string &path, const std::string &prefix) {
    if (prefix.empty() || path.size() < prefix.size()) {
        return false;
    }
    if (path.compare(0, prefix.size(), prefix) != 0) {
        return false;
    }
    if (path.size() == prefix.size()) {
        return true;
    }
    // /data/user/0/pkg must not match /data/user/0/pkgother
    return path[prefix.size()] == '/' || prefix.back() == '/';
}

bool matchesProcAlias(const char *path, const char *alias) {
    if (path == nullptr || alias == nullptr) {
        return false;
    }
    if (strcmp(path, alias) == 0) {
        return true;
    }
    // /proc/1234/maps is the same file as /proc/self/maps for our own pid.
    const char *selfMarker = strstr(alias, "/self/");
    if (selfMarker == nullptr) {
        return false;
    }
    char pidForm[64];
    int prefixLength = static_cast<int>(selfMarker - alias);
    int written = snprintf(pidForm, sizeof(pidForm), "%.*s/%d/%s", prefixLength, alias,
                           static_cast<int>(getpid()), selfMarker + 6);
    return written > 0 && strcmp(path, pidForm) == 0;
}

bool copyInto(const std::string &value, char *buffer, size_t bufferSize) {
    if (value.size() + 1 > bufferSize) {
        return false;
    }
    memcpy(buffer, value.c_str(), value.size() + 1);
    return true;
}

}  // namespace

void ioAddRule(const char *from, const char *to) {
    if (from == nullptr || to == nullptr || from[0] == '\0' || to[0] == '\0') {
        return;
    }
    pthread_rwlock_wrlock(&g_lock);
    for (Rule &rule : g_rules) {
        if (rule.from == from) {
            rule.to = to;
            pthread_rwlock_unlock(&g_lock);
            return;
        }
    }
    g_rules.push_back(Rule{from, to});
    pthread_rwlock_unlock(&g_lock);
    LOGD("io rule: %s -> %s", from, to);
}

void ioAddWhitelist(const char *path) {
    if (path == nullptr || path[0] == '\0') {
        return;
    }
    pthread_rwlock_wrlock(&g_lock);
    g_whitelist.push_back(std::string(path));
    pthread_rwlock_unlock(&g_lock);
}

void ioClearRules() {
    pthread_rwlock_wrlock(&g_lock);
    g_rules.clear();
    g_whitelist.clear();
    g_procMapsTarget.clear();
    g_procCmdlineTarget.clear();
    pthread_rwlock_unlock(&g_lock);
}

int ioRuleCount() {
    pthread_rwlock_rdlock(&g_lock);
    int count = static_cast<int>(g_rules.size());
    pthread_rwlock_unlock(&g_lock);
    return count;
}

void ioSetProcRedirects(const char *mapsPath, const char *cmdlinePath) {
    pthread_rwlock_wrlock(&g_lock);
    g_procMapsTarget = mapsPath != nullptr ? mapsPath : "";
    g_procCmdlineTarget = cmdlinePath != nullptr ? cmdlinePath : "";
    pthread_rwlock_unlock(&g_lock);
}

const char *ioRedirect(const char *path, char *buffer, size_t bufferSize) {
    if (path == nullptr || buffer == nullptr || bufferSize == 0) {
        return path;
    }
    // Relative paths keep their dirfd-relative meaning; rewriting them would change semantics.
    if (path[0] != '/') {
        return path;
    }
    if (g_redirectDepth > 0) {
        return path;
    }

    DepthGuard guard;

    pthread_rwlock_rdlock(&g_lock);

    if (!g_procMapsTarget.empty() && matchesProcAlias(path, "/proc/self/maps")) {
        bool copied = copyInto(g_procMapsTarget, buffer, bufferSize);
        pthread_rwlock_unlock(&g_lock);
        return copied ? buffer : path;
    }
    if (!g_procCmdlineTarget.empty() && matchesProcAlias(path, "/proc/self/cmdline")) {
        bool copied = copyInto(g_procCmdlineTarget, buffer, bufferSize);
        pthread_rwlock_unlock(&g_lock);
        return copied ? buffer : path;
    }

    const Rule *best = nullptr;
    for (const Rule &rule : g_rules) {
        if (!isPrefixMatch(path, rule.from)) {
            continue;
        }
        if (best == nullptr || rule.from.size() > best->from.size()) {
            best = &rule;
        }
    }

    if (best == nullptr) {
        pthread_rwlock_unlock(&g_lock);
        return path;
    }

    for (const std::string &allowed : g_whitelist) {
        if (isPrefixMatch(path, allowed)) {
            pthread_rwlock_unlock(&g_lock);
            return path;
        }
    }

    std::string rewritten = best->to;
    const char *remainder = path + best->from.size();
    if (!rewritten.empty() && rewritten.back() == '/' && remainder[0] == '/') {
        rewritten.pop_back();
    }
    rewritten += remainder;

    bool copied = copyInto(rewritten, buffer, bufferSize);
    pthread_rwlock_unlock(&g_lock);
    if (!copied) {
        LOGW("io redirect: target path too long for %s", path);
        return path;
    }
    return buffer;
}

namespace {

// --- hooked libc entry points -------------------------------------------------------------

int (*orig_open)(const char *, int, ...) = nullptr;
int (*orig_openat)(int, const char *, int, ...) = nullptr;
FILE *(*orig_fopen)(const char *, const char *) = nullptr;
int (*orig_stat)(const char *, struct stat *) = nullptr;
int (*orig_lstat)(const char *, struct stat *) = nullptr;
int (*orig_access)(const char *, int) = nullptr;
int (*orig_faccessat)(int, const char *, int, int) = nullptr;
int (*orig_unlink)(const char *) = nullptr;
int (*orig_unlinkat)(int, const char *, int) = nullptr;
int (*orig_rename)(const char *, const char *) = nullptr;
int (*orig_renameat)(int, const char *, int, const char *) = nullptr;
int (*orig_mkdir)(const char *, mode_t) = nullptr;
int (*orig_mkdirat)(int, const char *, mode_t) = nullptr;
DIR *(*orig_opendir)(const char *) = nullptr;
int (*orig_rmdir)(const char *) = nullptr;
ssize_t (*orig_readlink)(const char *, char *, size_t) = nullptr;
ssize_t (*orig_readlinkat)(int, const char *, char *, size_t) = nullptr;
int (*orig_fstatat)(int, const char *, struct stat *, int) = nullptr;
// `statx` takes a struct statx that only exists from API 30 in the NDK headers; the hook only
// forwards the pointer, so it stays ABI-correct on every compile SDK.
int (*orig_statx)(int, const char *, int, unsigned int, void *) = nullptr;
int (*orig_creat)(const char *, mode_t) = nullptr;
int (*orig_truncate)(const char *, off_t) = nullptr;
int (*orig_link)(const char *, const char *) = nullptr;
int (*orig_linkat)(int, const char *, int, const char *, int) = nullptr;
int (*orig_symlink)(const char *, const char *) = nullptr;
int (*orig_symlinkat)(const char *, int, const char *) = nullptr;
int (*orig_chmod)(const char *, mode_t) = nullptr;
int (*orig_fchmodat)(int, const char *, mode_t, int) = nullptr;
int (*orig_chown)(const char *, uid_t, gid_t) = nullptr;
int (*orig_fchownat)(int, const char *, uid_t, gid_t, int) = nullptr;
int (*orig_lchown)(const char *, uid_t, gid_t) = nullptr;
int (*orig_utimensat)(int, const char *, const struct timespec *, int) = nullptr;
int (*orig_scandir)(const char *, struct dirent ***,
                    int (*)(const struct dirent *),
                    int (*)(const struct dirent **, const struct dirent **)) = nullptr;
int (*orig_remove)(const char *) = nullptr;
int (*orig_statfs)(const char *, struct statfs *) = nullptr;
int (*orig___statfs)(const char *, struct statfs *) = nullptr;
#if !defined(__LP64__)
int (*orig_stat64)(const char *, struct stat64 *) = nullptr;
int (*orig_lstat64)(const char *, struct stat64 *) = nullptr;
int (*orig_fstatat64)(int, const char *, struct stat64 *, int) = nullptr;
int (*orig_truncate64)(const char *, off64_t) = nullptr;
#endif

mode_t extractMode(int flags, va_list args) {
    if ((flags & O_CREAT) != 0
#ifdef O_TMPFILE
            || (flags & O_TMPFILE) == O_TMPFILE
#endif
            ) {
        return static_cast<mode_t>(va_arg(args, int));
    }
    return 0;
}

int hooked_open(const char *pathname, int flags, ...) {
    va_list args;
    va_start(args, flags);
    mode_t mode = extractMode(flags, args);
    va_end(args);

    char buffer[PATH_MAX];
    const char *target = ioRedirect(pathname, buffer, sizeof(buffer));
    return orig_open != nullptr ? orig_open(target, flags, mode) : -1;
}

int hooked_openat(int dirfd, const char *pathname, int flags, ...) {
    va_list args;
    va_start(args, flags);
    mode_t mode = extractMode(flags, args);
    va_end(args);

    char buffer[PATH_MAX];
    const char *target = ioRedirect(pathname, buffer, sizeof(buffer));
    return orig_openat != nullptr ? orig_openat(dirfd, target, flags, mode) : -1;
}

FILE *hooked_fopen(const char *pathname, const char *mode) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(pathname, buffer, sizeof(buffer));
    return orig_fopen != nullptr ? orig_fopen(target, mode) : nullptr;
}

int hooked_stat(const char *path, struct stat *buf) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_stat != nullptr ? orig_stat(target, buf) : -1;
}

int hooked_lstat(const char *path, struct stat *buf) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_lstat != nullptr ? orig_lstat(target, buf) : -1;
}

#if !defined(__LP64__)
int hooked_stat64(const char *path, struct stat64 *buf) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_stat64 != nullptr ? orig_stat64(target, buf) : -1;
}

int hooked_lstat64(const char *path, struct stat64 *buf) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_lstat64 != nullptr ? orig_lstat64(target, buf) : -1;
}
#endif

int hooked_access(const char *path, int mode) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_access != nullptr ? orig_access(target, mode) : -1;
}

int hooked_faccessat(int dirfd, const char *path, int mode, int flags) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_faccessat != nullptr ? orig_faccessat(dirfd, target, mode, flags) : -1;
}

int hooked_unlink(const char *path) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_unlink != nullptr ? orig_unlink(target) : -1;
}

int hooked_unlinkat(int dirfd, const char *path, int flags) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_unlinkat != nullptr ? orig_unlinkat(dirfd, target, flags) : -1;
}

int hooked_rename(const char *oldPath, const char *newPath) {
    char oldBuffer[PATH_MAX];
    char newBuffer[PATH_MAX];
    const char *oldTarget = ioRedirect(oldPath, oldBuffer, sizeof(oldBuffer));
    const char *newTarget = ioRedirect(newPath, newBuffer, sizeof(newBuffer));
    return orig_rename != nullptr ? orig_rename(oldTarget, newTarget) : -1;
}

int hooked_renameat(int oldDirFd, const char *oldPath, int newDirFd, const char *newPath) {
    char oldBuffer[PATH_MAX];
    char newBuffer[PATH_MAX];
    const char *oldTarget = ioRedirect(oldPath, oldBuffer, sizeof(oldBuffer));
    const char *newTarget = ioRedirect(newPath, newBuffer, sizeof(newBuffer));
    return orig_renameat != nullptr
           ? orig_renameat(oldDirFd, oldTarget, newDirFd, newTarget)
           : -1;
}

int hooked_mkdir(const char *path, mode_t mode) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_mkdir != nullptr ? orig_mkdir(target, mode) : -1;
}

int hooked_mkdirat(int dirfd, const char *path, mode_t mode) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_mkdirat != nullptr ? orig_mkdirat(dirfd, target, mode) : -1;
}

DIR *hooked_opendir(const char *path) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_opendir != nullptr ? orig_opendir(target) : nullptr;
}

int hooked_rmdir(const char *path) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_rmdir != nullptr ? orig_rmdir(target) : -1;
}

ssize_t hooked_readlink(const char *path, char *buf, size_t size) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_readlink != nullptr ? orig_readlink(target, buf, size) : -1;
}

int hooked_statfs(const char *path, struct statfs *buf) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_statfs != nullptr ? orig_statfs(target, buf) : -1;
}

int hooked___statfs(const char *path, struct statfs *buf) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig___statfs != nullptr ? orig___statfs(target, buf) : -1;
}

ssize_t hooked_readlinkat(int dirfd, const char *path, char *buf, size_t size) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_readlinkat != nullptr ? orig_readlinkat(dirfd, target, buf, size) : -1;
}

int hooked_fstatat(int dirfd, const char *path, struct stat *buf, int flags) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_fstatat != nullptr ? orig_fstatat(dirfd, target, buf, flags) : -1;
}

int hooked_statx(int dirfd, const char *path, int flags, unsigned int mask, void *buf) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_statx != nullptr ? orig_statx(dirfd, target, flags, mask, buf) : -1;
}

int hooked_creat(const char *path, mode_t mode) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_creat != nullptr ? orig_creat(target, mode) : -1;
}

int hooked_truncate(const char *path, off_t length) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_truncate != nullptr ? orig_truncate(target, length) : -1;
}

int hooked_link(const char *oldPath, const char *newPath) {
    char oldBuffer[PATH_MAX];
    char newBuffer[PATH_MAX];
    const char *oldTarget = ioRedirect(oldPath, oldBuffer, sizeof(oldBuffer));
    const char *newTarget = ioRedirect(newPath, newBuffer, sizeof(newBuffer));
    return orig_link != nullptr ? orig_link(oldTarget, newTarget) : -1;
}

int hooked_linkat(int oldDirFd, const char *oldPath, int newDirFd, const char *newPath,
                  int flags) {
    char oldBuffer[PATH_MAX];
    char newBuffer[PATH_MAX];
    const char *oldTarget = ioRedirect(oldPath, oldBuffer, sizeof(oldBuffer));
    const char *newTarget = ioRedirect(newPath, newBuffer, sizeof(newBuffer));
    return orig_linkat != nullptr
           ? orig_linkat(oldDirFd, oldTarget, newDirFd, newTarget, flags)
           : -1;
}

int hooked_symlink(const char *target, const char *linkPath) {
    char buffer[PATH_MAX];
    // Only the link's own path is a filesystem location; its target is content and stays as-is.
    const char *linkTarget = ioRedirect(linkPath, buffer, sizeof(buffer));
    return orig_symlink != nullptr ? orig_symlink(target, linkTarget) : -1;
}

int hooked_symlinkat(const char *target, int dirfd, const char *linkPath) {
    char buffer[PATH_MAX];
    const char *linkTarget = ioRedirect(linkPath, buffer, sizeof(buffer));
    return orig_symlinkat != nullptr ? orig_symlinkat(target, dirfd, linkTarget) : -1;
}

int hooked_chmod(const char *path, mode_t mode) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_chmod != nullptr ? orig_chmod(target, mode) : -1;
}

int hooked_fchmodat(int dirfd, const char *path, mode_t mode, int flags) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_fchmodat != nullptr ? orig_fchmodat(dirfd, target, mode, flags) : -1;
}

int hooked_chown(const char *path, uid_t owner, gid_t group) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_chown != nullptr ? orig_chown(target, owner, group) : -1;
}

int hooked_fchownat(int dirfd, const char *path, uid_t owner, gid_t group, int flags) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_fchownat != nullptr ? orig_fchownat(dirfd, target, owner, group, flags) : -1;
}

int hooked_lchown(const char *path, uid_t owner, gid_t group) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_lchown != nullptr ? orig_lchown(target, owner, group) : -1;
}

int hooked_utimensat(int dirfd, const char *path, const struct timespec times[2], int flags) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_utimensat != nullptr ? orig_utimensat(dirfd, target, times, flags) : -1;
}

int hooked_scandir(const char *path, struct dirent ***namelist,
                   int (*filter)(const struct dirent *),
                   int (*compar)(const struct dirent **, const struct dirent **)) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_scandir != nullptr ? orig_scandir(target, namelist, filter, compar) : -1;
}

int hooked_remove(const char *path) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_remove != nullptr ? orig_remove(target) : -1;
}

#if !defined(__LP64__)
int hooked_fstatat64(int dirfd, const char *path, struct stat64 *buf, int flags) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_fstatat64 != nullptr ? orig_fstatat64(dirfd, target, buf, flags) : -1;
}

int hooked_truncate64(const char *path, off64_t length) {
    char buffer[PATH_MAX];
    const char *target = ioRedirect(path, buffer, sizeof(buffer));
    return orig_truncate64 != nullptr ? orig_truncate64(target, length) : -1;
}
#endif

struct InstallTarget {
    const char *symbol;
    void *replacement;
    void **original;
};

}  // namespace

int ioInstallHooks() {
    const InstallTarget targets[] = {
            {"open", reinterpret_cast<void *>(hooked_open), reinterpret_cast<void **>(&orig_open)},
            {"openat", reinterpret_cast<void *>(hooked_openat),
             reinterpret_cast<void **>(&orig_openat)},
            {"fopen", reinterpret_cast<void *>(hooked_fopen),
             reinterpret_cast<void **>(&orig_fopen)},
            {"stat", reinterpret_cast<void *>(hooked_stat), reinterpret_cast<void **>(&orig_stat)},
            {"lstat", reinterpret_cast<void *>(hooked_lstat),
             reinterpret_cast<void **>(&orig_lstat)},
            {"access", reinterpret_cast<void *>(hooked_access),
             reinterpret_cast<void **>(&orig_access)},
            {"faccessat", reinterpret_cast<void *>(hooked_faccessat),
             reinterpret_cast<void **>(&orig_faccessat)},
            {"unlink", reinterpret_cast<void *>(hooked_unlink),
             reinterpret_cast<void **>(&orig_unlink)},
            {"unlinkat", reinterpret_cast<void *>(hooked_unlinkat),
             reinterpret_cast<void **>(&orig_unlinkat)},
            {"rename", reinterpret_cast<void *>(hooked_rename),
             reinterpret_cast<void **>(&orig_rename)},
            {"renameat", reinterpret_cast<void *>(hooked_renameat),
             reinterpret_cast<void **>(&orig_renameat)},
            {"mkdir", reinterpret_cast<void *>(hooked_mkdir),
             reinterpret_cast<void **>(&orig_mkdir)},
            {"mkdirat", reinterpret_cast<void *>(hooked_mkdirat),
             reinterpret_cast<void **>(&orig_mkdirat)},
            {"opendir", reinterpret_cast<void *>(hooked_opendir),
             reinterpret_cast<void **>(&orig_opendir)},
            {"rmdir", reinterpret_cast<void *>(hooked_rmdir),
             reinterpret_cast<void **>(&orig_rmdir)},
            {"readlink", reinterpret_cast<void *>(hooked_readlink),
             reinterpret_cast<void **>(&orig_readlink)},
            {"statfs", reinterpret_cast<void *>(hooked_statfs),
             reinterpret_cast<void **>(&orig_statfs)},
            {"__statfs", reinterpret_cast<void *>(hooked___statfs),
             reinterpret_cast<void **>(&orig___statfs)},
            // The rest of the path-taking libc surface, so no file operation escapes the sandbox
            // through a call that was not on the original short list.
            {"readlinkat", reinterpret_cast<void *>(hooked_readlinkat),
             reinterpret_cast<void **>(&orig_readlinkat)},
            {"fstatat", reinterpret_cast<void *>(hooked_fstatat),
             reinterpret_cast<void **>(&orig_fstatat)},
            {"statx", reinterpret_cast<void *>(hooked_statx),
             reinterpret_cast<void **>(&orig_statx)},
            {"creat", reinterpret_cast<void *>(hooked_creat),
             reinterpret_cast<void **>(&orig_creat)},
            {"truncate", reinterpret_cast<void *>(hooked_truncate),
             reinterpret_cast<void **>(&orig_truncate)},
            {"link", reinterpret_cast<void *>(hooked_link),
             reinterpret_cast<void **>(&orig_link)},
            {"linkat", reinterpret_cast<void *>(hooked_linkat),
             reinterpret_cast<void **>(&orig_linkat)},
            {"symlink", reinterpret_cast<void *>(hooked_symlink),
             reinterpret_cast<void **>(&orig_symlink)},
            {"symlinkat", reinterpret_cast<void *>(hooked_symlinkat),
             reinterpret_cast<void **>(&orig_symlinkat)},
            {"chmod", reinterpret_cast<void *>(hooked_chmod),
             reinterpret_cast<void **>(&orig_chmod)},
            {"fchmodat", reinterpret_cast<void *>(hooked_fchmodat),
             reinterpret_cast<void **>(&orig_fchmodat)},
            {"chown", reinterpret_cast<void *>(hooked_chown),
             reinterpret_cast<void **>(&orig_chown)},
            {"fchownat", reinterpret_cast<void *>(hooked_fchownat),
             reinterpret_cast<void **>(&orig_fchownat)},
            {"lchown", reinterpret_cast<void *>(hooked_lchown),
             reinterpret_cast<void **>(&orig_lchown)},
            {"utimensat", reinterpret_cast<void *>(hooked_utimensat),
             reinterpret_cast<void **>(&orig_utimensat)},
            {"scandir", reinterpret_cast<void *>(hooked_scandir),
             reinterpret_cast<void **>(&orig_scandir)},
            {"remove", reinterpret_cast<void *>(hooked_remove),
             reinterpret_cast<void **>(&orig_remove)},
#if !defined(__LP64__)
            {"stat64", reinterpret_cast<void *>(hooked_stat64),
             reinterpret_cast<void **>(&orig_stat64)},
            {"lstat64", reinterpret_cast<void *>(hooked_lstat64),
             reinterpret_cast<void **>(&orig_lstat64)},
            {"fstatat64", reinterpret_cast<void *>(hooked_fstatat64),
             reinterpret_cast<void **>(&orig_fstatat64)},
            {"truncate64", reinterpret_cast<void *>(hooked_truncate64),
             reinterpret_cast<void **>(&orig_truncate64)},
#endif
    };

    int installed = 0;
    std::vector<void *> alreadyHooked;
    for (const InstallTarget &target : targets) {
        void *address = findGlobalSymbol(target.symbol);
        if (address == nullptr) {
            address = findSymbol("libc.so", target.symbol);
        }
        if (address == nullptr) {
            // Not every ABI exports every alias (open64/fopen64 are macros on LP64).
            LOGD("io hook: %s not available on this ABI", target.symbol);
            continue;
        }
        bool duplicate = false;
        for (void *seen : alreadyHooked) {
            if (seen == address) {
                duplicate = true;
                break;
            }
        }
        if (duplicate) {
            continue;
        }
        if (hook(address, target.replacement, target.original)) {
            alreadyHooked.push_back(address);
            ++installed;
        }
    }

    LOGI("io hooks installed: %d", installed);
    return installed;
}

}  // namespace reclone
