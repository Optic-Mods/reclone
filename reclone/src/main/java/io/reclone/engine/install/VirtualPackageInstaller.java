package io.reclone.engine.install;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;

import androidx.core.content.pm.PackageInfoCompat;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import io.reclone.engine.BuildConfig;
import io.reclone.engine.api.InstallSource;
import io.reclone.engine.api.VirtualAppInfo;
import io.reclone.engine.api.VirtualAppStatus;
import io.reclone.engine.diagnostics.Log;

/**
 * Copies the APK set of a virtual app into engine-owned storage and extracts the metadata the
 * guest runtime needs (launch component, requested permissions, label, version, splits).
 *
 * <p>The layout is ours (`VirtualPackageLayout`): the app lives in `virtual/apps/<pkg>` and the
 * guest data in `virtual/users/<uid>/<pkg>`. A virtual app is only considered
 * installed once `base.apk` exists under {@link VirtualPackageLayout#getApkFile()} and can be
 * parsed again from there. Every failure path removes the partially written directory, so a broken
 * install is never left behind and never becomes launchable.
 *
 * <p><b>Split APKs are first class.</b> BlackBox copies one `base.apk` and follows
 * {@code NativeUtils.copyNativeLib} on that single file. A modern Play app is distributed as
 * `base` + `split_config.<abi>` + `split_config.<density>` + language splits, where the resources
 * live in the config splits and the {@code .so} files usually live in the ABI split — which is why
 * such apps fail there with {@code Resources$NotFoundException} or {@code UnsatisfiedLinkError}.
 * This installer copies every split into `data/app/<pkg>/split/<splitName>.apk`, records the set
 * in `package.conf`, and extracts native libraries from the base <em>and</em> every split.
 */
public final class VirtualPackageInstaller {

    private static final String TAG = "VirtualInstall";

    private static final int BUFFER_SIZE = 8192;

    private final Context context;
    private final File root;

    public VirtualPackageInstaller(Context context) {
        this.context = context;
        this.root = VirtualPackageLayout.rootFor(context.getCacheDir());
    }

    /** The engine's private root (`<host data>/virtual`), used to migrate old records. */
    public File root() {
        return root;
    }

    public VirtualPackageLayout layout(String packageName, int userId) {
        return VirtualStorage.layout(context, packageName, userId);
    }

    /**
     * Moves an install written by a pre-`blackbox` build into the current layout.
     *
     * @return the layout as it is on disk now; `null` when nothing is installed for this app
     */
    public VirtualPackageLayout migrate(String packageName, int userId) {
        if (!VirtualPackageLayout.Companion.isSafePackageName(packageName)) {
            return null;
        }
        VirtualPackageLayout layout = layout(packageName, userId);
        File legacy = new File(
                VirtualPackageLayout.legacyUserRoot(context.getFilesDir(), userId), packageName);
        if (!legacy.isDirectory()) {
            return layout.isInstalled() ? layout : null;
        }
        if (!layout.migrateFrom(legacy)) {
            Log.w(TAG, "could not migrate the old install of " + packageName);
            return layout.isInstalled() ? layout : null;
        }
        Log.i(TAG, "migrated " + packageName + " from " + legacy + " to " + layout.getApkFile());
        // The APK was moved; the copy in the old tree no longer exists.
        return layout.isInstalled() ? layout : null;
    }

    public InstallOutcome install(InstallSource source, int userId) {
        if (source instanceof InstallSource.HostPackage) {
            return installHostPackage(((InstallSource.HostPackage) source).getPackageName(), userId);
        }
        if (source instanceof InstallSource.ApkUri) {
            InstallSource.ApkUri apkUri = (InstallSource.ApkUri) source;
            return installApkUri(apkUri.getUri(), apkUri.getSplitUris(), apkUri.getObbUri(), userId);
        }
        return new InstallOutcome(false, "Unsupported install source");
    }

    /**
     * Removes an app for one virtual user. The host app itself is never touched, and another
     * virtual user's install of the same package keeps working.
     */
    public boolean remove(String packageName, int userId) {
        try {
            return layout(packageName, userId).deleteForUser();
        } catch (RuntimeException error) {
            return false;
        }
    }

    public boolean clearData(String packageName, int userId) {
        VirtualPackageLayout layout = layout(packageName, userId);
        if (!layout.isInstalled()) {
            return false;
        }
        File[] directories = {
                layout.getDataDir(),
                layout.getFilesDir(),
                layout.getCacheDir(),
                layout.getDatabasesDir(),
                layout.getDataLibDir(),
                layout.getDeDataDir(),
                layout.getExternalDir(),
                layout.getExternalObbDir()
        };
        for (File directory : directories) {
            if (directory.exists() && !deleteRecursively(directory)) {
                return false;
            }
            if (!directory.mkdirs()) {
                return false;
            }
        }
        // The apk itself stays: clearing data must not turn the app back into "not installed".
        return true;
    }

    private InstallOutcome installHostPackage(String packageName, int userId) {
        if (!VirtualPackageLayout.Companion.isSafePackageName(packageName)) {
            return new InstallOutcome(false, "Invalid package name");
        }
        ApplicationInfo info;
        try {
            info = context.getPackageManager().getApplicationInfo(packageName, 0);
        } catch (PackageManager.NameNotFoundException error) {
            return new InstallOutcome(false, "Application is not installed on this device");
        }
        File apk = new File(info.sourceDir == null ? "" : info.sourceDir);
        if (!apk.isFile()) {
            return new InstallOutcome(false, "Application APK is not readable");
        }
        // A cloned app is usually a split install on the device already. Without this the clone
        // would silently be the base APK alone, which is exactly the case that fails at runtime.
        List<SplitSource> splits = new ArrayList<>();
        String[] splitDirs = info.splitSourceDirs;
        String[] splitNames = info.splitNames;
        if (splitDirs != null) {
            for (int index = 0; index < splitDirs.length; index++) {
                if (splitDirs[index] == null) {
                    continue;
                }
                String hint = splitNames != null && index < splitNames.length
                        ? splitNames[index]
                        : "";
                splits.add(new SplitSource(new File(splitDirs[index]), hint));
            }
        }
        String launcher = launcherComponentForInstalledPackage(packageName);
        return copyIntoPlace(packageName, userId, apk, splits, launcher, null);
    }

    private InstallOutcome installApkUri(
            String uriString, List<String> splitUris, String obbUriString, int userId) {
        List<File> temporaries = new ArrayList<>();
        File base;
        try {
            base = materialize(uriString, "incoming", temporaries);
        } catch (Exception error) {
            return new InstallOutcome(false, "APK could not be read: " + error.getMessage());
        }
        if (base == null) {
            return new InstallOutcome(false, "APK could not be opened");
        }
        List<SplitSource> splits = new ArrayList<>();
        try {
            if (splitUris != null) {
                for (int index = 0; index < splitUris.size(); index++) {
                    File split = materialize(splitUris.get(index), "split" + index, temporaries);
                    if (split == null) {
                        continue;
                    }
                    splits.add(new SplitSource(split, ""));
                }
            }
            if (!base.isFile() || base.length() == 0L) {
                return new InstallOutcome(false, "APK file is empty or missing");
            }
            String packageName = readPackageName(base);
            if (packageName == null) {
                return new InstallOutcome(false, "File is not a valid APK");
            }
            File obb = null;
            if (obbUriString != null && !obbUriString.isEmpty()) {
                obb = materialize(obbUriString, "obb", temporaries);
                if (obb == null || !obb.isFile() || obb.length() == 0L) {
                    // A missing expansion is not fatal: the app installs, it just cannot use the
                    // assets the OBB was supposed to carry.
                    Log.w(TAG, "the OBB expansion of " + packageName + " could not be read");
                    obb = null;
                }
            }
            return copyIntoPlace(packageName, userId, base, splits, "", obb);
        } finally {
            for (File temporary : temporaries) {
                deleteRecursively(temporary);
            }
        }
    }

    /**
     * Resolves one install source to a local file, downloading content URIs into the cache.
     *
     * @param temporaries receives every file this method created, so the caller can delete them
     */
    private File materialize(String uriString, String prefix, List<File> temporaries) {
        Uri uri = Uri.parse(uriString);
        if (uri.getScheme() == null || "file".equals(uri.getScheme())) {
            return new File(uri.getPath() == null ? "" : uri.getPath());
        }
        File temp = new File(context.getCacheDir(),
                "install-" + prefix + "-" + System.nanoTime() + ".apk");
        try (InputStream stream = context.getContentResolver().openInputStream(uri)) {
            if (stream == null) {
                return null;
            }
            try (OutputStream output = new FileOutputStream(temp)) {
                copy(stream, output);
            }
            temporaries.add(temp);
            return temp;
        } catch (Exception error) {
            deleteRecursively(temp);
            return null;
        }
    }

    private InstallOutcome copyIntoPlace(
            String packageName,
            int userId,
            File sourceApk,
            List<SplitSource> splits,
            String launcher,
            File obbFile) {
        if (!VirtualPackageLayout.Companion.isSafePackageName(packageName)) {
            return new InstallOutcome(false, "Invalid package name");
        }
        ArchiveMetadata metadata = readMetadata(sourceApk, packageName);
        if (metadata == null) {
            return new InstallOutcome(false, "APK could not be parsed");
        }
        // The ABI check has to run over the whole set: an ABI split carries the .so files, so a
        // base-only check would reject an APK set that can actually run.
        Set<String> abis = new LinkedHashSet<>(apkAbiDirectories(sourceApk));
        for (SplitSource split : splits) {
            abis.addAll(apkAbiDirectories(split.file));
        }
        AbiSupport.AbiVerdict abi = AbiSupport.INSTANCE.check(abis, usableDeviceAbis());
        if (abi instanceof AbiSupport.AbiVerdict.Unsupported) {
            Set<String> apkAbis = ((AbiSupport.AbiVerdict.Unsupported) abi).getApkAbis();
            return new InstallOutcome(false,
                    "APK has no native libraries this build can run ("
                            + join(apkAbis) + ")");
        }

        VirtualPackageLayout layout = layout(packageName, userId);
        // Only this user's tree is reset. The APK copy is shared by every virtual user, so a
        // blanket delete here would wipe the data of the app installed for another user.
        layout.deleteForUser();
        for (File directory : layout.directories()) {
            if (!directory.isDirectory() && !directory.mkdirs()) {
                layout.deleteForUser();
                return new InstallOutcome(false, "Could not create virtual storage");
            }
        }
        if (!copyApk(sourceApk, layout.getApkFile())) {
            layout.deleteForUser();
            return new InstallOutcome(false, "Could not copy APK");
        }

        // Splits: stored as <splitName>.apk so the guest can rebuild splitNames/splitSourceDirs.
        List<String> splitNames = new ArrayList<>();
        List<String> splitPaths = new ArrayList<>();
        for (SplitSource split : splits) {
            String splitName = resolveSplitName(split, packageName);
            if (splitName == null) {
                Log.w(TAG, "skipping an unidentified split: " + split.file);
                continue;
            }
            if (splitNames.contains(splitName)) {
                continue;
            }
            File target = layout.splitFile(splitName);
            if (!copyApk(split.file, target)) {
                Log.w(TAG, "could not copy split " + splitName + " of " + packageName);
                continue;
            }
            splitNames.add(splitName);
            splitPaths.add(target.getAbsolutePath());
        }
        if (!splitNames.isEmpty()) {
            Log.i(TAG, "copied " + splitNames.size() + " split(s) for " + packageName
                    + ": " + join(splitNames));
        }

        if (obbFile != null) {
            // Android's own naming, which is where an app looks for its expansion file.
            String obbName = "main." + metadata.getVersionCode() + "." + packageName + ".obb";
            File obbTarget = new File(layout.getExternalObbDir(), obbName);
            if (copyApk(obbFile, obbTarget)) {
                Log.i(TAG, "placed OBB expansion " + obbName);
            } else {
                Log.w(TAG, "could not place the OBB expansion of " + packageName);
            }
        }

        if (!layout.isInstalled()) {
            layout.deleteForUser();
            return new InstallOutcome(false, "APK copy is empty");
        }
        // Re-parse the copy: a truncated copy must not become a launchable app.
        ArchiveMetadata verified = readMetadata(layout.getApkFile(), packageName);
        if (verified == null || !packageName.equals(verified.getPackageName())) {
            layout.deleteForUser();
            return new InstallOutcome(false, "APK copy could not be verified");
        }

        // Native code has to exist as a real file: System.loadLibrary cannot read inside an APK,
        // and the guest class loader gets this directory as its library search path. A failure is
        // not fatal - a pure-Java app needs nothing, and an app that does need it reports the
        // missing library itself instead of being rejected at install time.
        if (abi instanceof AbiSupport.AbiVerdict.Supported) {
            String supportedAbi = ((AbiSupport.AbiVerdict.Supported) abi).getAbi();
            List<File> archives = new ArrayList<>();
            archives.add(layout.getApkFile());
            archives.addAll(layout.splitFiles());
            int extracted = extractNativeLibraries(layout, supportedAbi, archives);
            Log.i(TAG, "extracted " + extracted + " native libraries for " + supportedAbi);
        }

        String mainActivity = launcher.isEmpty() ? metadata.launchActivity : launcher;
        long installedAt = System.currentTimeMillis();
        PackageConf conf = new PackageConf(
                packageName,
                metadata.label,
                metadata.versionName,
                metadata.versionCode,
                mainActivity,
                splitNames,
                installedAt);
        if (!layout.writeConf(conf)) {
            Log.w(TAG, "could not write " + layout.getPackageConf());
        }

        VirtualAppInfo app = new VirtualAppInfo(
                packageName,
                metadata.label,
                metadata.versionName,
                metadata.versionCode,
                sourceApk.getAbsolutePath(),
                userId,
                installedAt,
                VirtualAppStatus.INSTALLED,
                layout.getApkFile().getAbsolutePath(),
                mainActivity,
                metadata.permissions,
                Collections.<String>emptyList(),
                VirtualAppInfo.NO_SLOT,
                splitPaths,
                splitNames);
        Log.i(TAG, "prepared " + packageName + " (" + app.getMainActivity() + ") at "
                + app.getVirtualApkPath()
                + (splitNames.isEmpty() ? "" : " with " + splitNames.size() + " split(s)"));
        return new InstallOutcome(true, app, "Added to ReClone");
    }

    /** Copies one APK into place and makes it read-only. */
    private boolean copyApk(File source, File target) {
        try (InputStream input = new FileInputStream(source);
             OutputStream output = new FileOutputStream(target)) {
            copy(input, output);
        } catch (Exception error) {
            Log.w(TAG, "could not copy " + source + " to " + target, error);
            return false;
        }
        // ART refuses to load a dex from a writable file (an injection guard), so the copy must be
        // read-only before the guest class loader can open it. Removing it later still works:
        // deleting a file needs write permission on its directory, not on the file itself.
        if (!target.setReadOnly()) {
            Log.w(TAG, "could not make " + target
                    + " read-only; the guest may refuse to load it");
        }
        return target.isFile() && target.length() > 0L;
    }

    /**
     * Works out a split's name.
     *
     * <p>Three sources, in order: the name the caller supplied (host installs know it from
     * `ApplicationInfo.splitNames`), the split APK's own manifest (some releases expose it as
     * `PackageInfo.splitNames`), and finally the file name, where the platform convention is
     * `split_config.arm64_v8a.apk` for the split `config.arm64_v8a`.
     *
     * @return a safe split name, or `null` when the split cannot be identified
     */
    private String resolveSplitName(SplitSource split, String expectedPackage) {
        if (split.name != null && !split.name.isEmpty()
                && VirtualPackageLayout.Companion.isSafeSplitName(split.name)) {
            return split.name;
        }
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageArchiveInfo(split.file.getAbsolutePath(), 0);
            if (info != null && expectedPackage.equals(info.packageName) && info.splitNames != null) {
                for (String candidate : info.splitNames) {
                    if (candidate != null && !candidate.isEmpty()
                            && VirtualPackageLayout.Companion.isSafeSplitName(candidate)) {
                        return candidate;
                    }
                }
            }
        } catch (Exception error) {
            Log.w(TAG, "could not read the split manifest of " + split.file, error);
        }
        String fileName = split.file.getName();
        if (fileName.endsWith(".apk")) {
            fileName = fileName.substring(0, fileName.length() - 4);
        }
        if (fileName.startsWith("split_")) {
            fileName = fileName.substring("split_".length());
        }
        return VirtualPackageLayout.Companion.isSafeSplitName(fileName) ? fileName : null;
    }

    /**
     * Copies `lib/<abi>/*.so` from every APK of the set into the package's lib directory.
     *
     * @return how many libraries were written
     */
    private int extractNativeLibraries(VirtualPackageLayout layout, String abi, List<File> archives) {
        int written = 0;
        String prefix = "lib/" + abi + "/";
        for (File apk : archives) {
            try (ZipFile zip = new ZipFile(apk)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (entry.isDirectory() || !name.startsWith(prefix) || !name.endsWith(".so")) {
                        continue;
                    }
                    String fileName = name.substring(prefix.length());
                    // Only a plain file name is taken from the archive, so a crafted entry such as
                    // lib/arm64-v8a/../../x.so cannot be written outside the lib directory.
                    if (fileName.indexOf('/') >= 0) {
                        continue;
                    }
                    File target = new File(layout.getLibDir(), fileName);
                    if (target.isFile() && target.length() == entry.getSize()) {
                        // Same library from the base APK already: the set is copied base first.
                        continue;
                    }
                    try (InputStream input = zip.getInputStream(entry);
                         OutputStream output = new FileOutputStream(target)) {
                        copy(input, output);
                    }
                    written++;
                }
            } catch (Exception error) {
                Log.w(TAG, "could not extract native libraries from " + apk, error);
            }
        }
        return written;
    }

    private String launcherComponentForInstalledPackage(String packageName) {
        try {
            Intent intent = context.getPackageManager().getLaunchIntentForPackage(packageName);
            if (intent == null || intent.getComponent() == null) {
                return "";
            }
            String className = intent.getComponent().getClassName();
            return className == null ? "" : className;
        } catch (Exception error) {
            return "";
        }
    }

    private String readPackageName(File apk) {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            return info == null ? null : info.packageName;
        } catch (Exception error) {
            return null;
        }
    }

    private ArchiveMetadata readMetadata(File apk, String fallbackPackageName) {
        int flags = PackageManager.GET_ACTIVITIES
                | PackageManager.GET_PERMISSIONS
                | PackageManager.GET_SERVICES
                | PackageManager.GET_RECEIVERS;
        PackageInfo packageInfo;
        try {
            packageInfo = context.getPackageManager()
                    .getPackageArchiveInfo(apk.getAbsolutePath(), flags);
        } catch (Exception error) {
            return null;
        }
        if (packageInfo == null) {
            return null;
        }
        ApplicationInfo applicationInfo = packageInfo.applicationInfo;
        if (applicationInfo == null) {
            return null;
        }
        applicationInfo.sourceDir = apk.getAbsolutePath();
        applicationInfo.publicSourceDir = apk.getAbsolutePath();

        List<ComponentCandidate> candidates = new ArrayList<>();
        ActivityInfo[] activities = packageInfo.activities;
        if (activities != null) {
            for (ActivityInfo activity : activities) {
                candidates.add(new ComponentCandidate(
                        activity.name,
                        activity.enabled,
                        // PackageManager.getPackageArchiveInfo() does not expose intent filters, so
                        // the resolver falls back to its documented name heuristic here. Installed
                        // host apps use getLaunchIntentForPackage() and never rely on this.
                        Collections.<String>emptyList(),
                        Collections.<String>emptyList()));
            }
        }

        String label;
        try {
            CharSequence resolved = context.getPackageManager()
                    .getApplicationLabel(applicationInfo);
            label = resolved == null ? fallbackPackageName : resolved.toString();
        } catch (Exception error) {
            label = fallbackPackageName;
        }

        String resolvedPackageName = packageInfo.packageName;
        if (resolvedPackageName == null || resolvedPackageName.trim().isEmpty()) {
            resolvedPackageName = fallbackPackageName;
        }
        String launchActivity = MainActivityResolver.INSTANCE.pick(candidates);
        List<String> permissions = packageInfo.requestedPermissions == null
                ? Collections.<String>emptyList()
                : Arrays.asList(packageInfo.requestedPermissions);

        return new ArchiveMetadata(
                resolvedPackageName,
                label,
                packageInfo.versionName == null ? "" : packageInfo.versionName,
                PackageInfoCompat.getLongVersionCode(packageInfo),
                launchActivity == null ? "" : launchActivity,
                permissions);
    }

    /**
     * Device ABIs this build can actually execute, most preferred first.
     *
     * <p>{@code Build.SUPPORTED_ABIS} describes the device, not the app: on an x86 emulator it
     * reports {@code x86_64/x86}, and an APK carrying only those would install and then fail in the
     * guest with {@code UnsatisfiedLinkError} because the engine's native core is not built for
     * them. Intersecting with {@code BuildConfig.SUPPORTED_ABIS} keeps the choice to ABIs that
     * really exist in this APK.
     */
    private static List<String> usableDeviceAbis() {
        List<String> engineAbis = Arrays.asList(BuildConfig.SUPPORTED_ABIS.split(","));
        List<String> usable = new ArrayList<>();
        for (String abi : Build.SUPPORTED_ABIS) {
            if (engineAbis.contains(abi)) {
                usable.add(abi);
            }
        }
        return usable;
    }

    private Set<String> apkAbiDirectories(File apk) {
        Set<String> abis = new LinkedHashSet<>();
        try (ZipFile zip = new ZipFile(apk)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (!name.startsWith("lib/")) {
                    continue;
                }
                String[] parts = name.split("/");
                if (parts.length < 2) {
                    continue;
                }
                String abi = parts[1];
                if (!abi.trim().isEmpty()) {
                    abis.add(abi);
                }
            }
        } catch (Exception error) {
            return Collections.emptySet();
        }
        return abis;
    }

    private static void copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        int read;
        while ((read = input.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
    }

    /** java.io.File has no recursive delete on the JVM, so the engine carries its own. */
    private static boolean deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return true;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        return file.delete();
    }

    private static String join(Iterable<String> values) {
        StringBuilder builder = new StringBuilder();
        for (String value : values) {
            if (builder.length() > 0) {
                builder.append(", ");
            }
            builder.append(value);
        }
        return builder.toString();
    }

    /** One APK of an install set: the base APK or a split, plus the name the caller knows. */
    private static final class SplitSource {

        final File file;
        final String name;

        SplitSource(File file, String name) {
            this.file = file;
            this.name = name == null ? "" : name;
        }
    }

    private static final class ArchiveMetadata {

        private final String packageName;
        private final String label;
        private final String versionName;
        private final long versionCode;
        private final String launchActivity;
        private final List<String> permissions;

        ArchiveMetadata(
                String packageName,
                String label,
                String versionName,
                long versionCode,
                String launchActivity,
                List<String> permissions) {
            this.packageName = packageName;
            this.label = label;
            this.versionName = versionName;
            this.versionCode = versionCode;
            this.launchActivity = launchActivity;
            this.permissions = permissions;
        }

        String getPackageName() {
            return packageName;
        }

        long getVersionCode() {
            return versionCode;
        }
    }
}
