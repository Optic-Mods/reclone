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
 * Copies the APK of a virtual app into engine-owned storage and extracts the metadata the guest
 * runtime needs (launch component, requested permissions, label, version).
 *
 * <p>A virtual app is only considered installed once its APK exists under
 * {@link VirtualPackageLayout#getApkFile()} and can be parsed again from there. Every failure path
 * removes the partially written directory, so a broken install is never left behind and never
 * becomes launchable.
 */
public final class VirtualPackageInstaller {

    private static final String TAG = "VirtualInstall";
    private static final String ROOT_DIR = "engine-files";

    private static final int BUFFER_SIZE = 8192;

    private final Context context;
    private final File root;

    public VirtualPackageInstaller(Context context) {
        this.context = context;
        this.root = new File(context.getFilesDir(), ROOT_DIR);
    }

    public VirtualPackageLayout layout(String packageName, int userId) {
        return new VirtualPackageLayout(root, userId, packageName);
    }

    public InstallOutcome install(InstallSource source, int userId) {
        if (source instanceof InstallSource.HostPackage) {
            return installHostPackage(((InstallSource.HostPackage) source).getPackageName(), userId);
        }
        if (source instanceof InstallSource.ApkUri) {
            return installApkUri(((InstallSource.ApkUri) source).getUri(), userId);
        }
        return new InstallOutcome(false, "Unsupported install source");
    }

    /** Removes the engine copy of an app. The host app itself is never touched. */
    public boolean remove(String packageName, int userId) {
        try {
            return layout(packageName, userId).deleteRecursively();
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
                layout.getDatabasesDir()
        };
        for (File directory : directories) {
            if (directory.exists() && !deleteRecursively(directory)) {
                return false;
            }
            if (!directory.mkdirs()) {
                return false;
            }
        }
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
        String launcher = launcherComponentForInstalledPackage(packageName);
        return copyIntoPlace(packageName, userId, apk, launcher);
    }

    private InstallOutcome installApkUri(String uriString, int userId) {
        Uri uri = Uri.parse(uriString);
        File source;
        if (uri.getScheme() == null || "file".equals(uri.getScheme())) {
            source = new File(uri.getPath() == null ? "" : uri.getPath());
        } else {
            File temp = new File(context.getCacheDir(), "incoming-" + System.nanoTime() + ".apk");
            try (InputStream stream = context.getContentResolver().openInputStream(uri)) {
                if (stream == null) {
                    return new InstallOutcome(false, "APK could not be opened");
                }
                try (OutputStream output = new FileOutputStream(temp)) {
                    copy(stream, output);
                }
                source = temp;
            } catch (Exception error) {
                deleteRecursively(temp);
                return new InstallOutcome(false, "APK could not be read: " + error.getMessage());
            }
        }
        if (!source.isFile() || source.length() == 0L) {
            return new InstallOutcome(false, "APK file is empty or missing");
        }
        String packageName = readPackageName(source);
        if (packageName == null) {
            return new InstallOutcome(false, "File is not a valid APK");
        }
        InstallOutcome outcome = copyIntoPlace(packageName, userId, source, "");
        if (source.getAbsolutePath().startsWith(context.getCacheDir().getAbsolutePath())) {
            deleteRecursively(source);
        }
        return outcome;
    }

    private InstallOutcome copyIntoPlace(
            String packageName,
            int userId,
            File sourceApk,
            String launcher) {
        if (!VirtualPackageLayout.Companion.isSafePackageName(packageName)) {
            return new InstallOutcome(false, "Invalid package name");
        }
        ArchiveMetadata metadata = readMetadata(sourceApk, packageName);
        if (metadata == null) {
            return new InstallOutcome(false, "APK could not be parsed");
        }
        AbiSupport.AbiVerdict abi = AbiSupport.INSTANCE.check(
                apkAbiDirectories(sourceApk), usableDeviceAbis());
        if (abi instanceof AbiSupport.AbiVerdict.Unsupported) {
            Set<String> apkAbis = ((AbiSupport.AbiVerdict.Unsupported) abi).getApkAbis();
            return new InstallOutcome(false,
                    "APK has no native libraries this build can run ("
                            + join(apkAbis) + ")");
        }

        VirtualPackageLayout layout = layout(packageName, userId);
        layout.deleteRecursively();
        for (File directory : layout.directories()) {
            if (!directory.isDirectory() && !directory.mkdirs()) {
                layout.deleteRecursively();
                return new InstallOutcome(false, "Could not create virtual storage");
            }
        }
        try (InputStream input = new FileInputStream(sourceApk);
             OutputStream output = new FileOutputStream(layout.getApkFile())) {
            copy(input, output);
        } catch (Exception error) {
            layout.deleteRecursively();
            return new InstallOutcome(false, "Could not copy APK: " + error.getMessage());
        }
        // ART refuses to load a dex from a writable file (an injection guard), so the copy must be
        // read-only before the guest class loader can open it. Removing it later still works:
        // deleting a file needs write permission on its directory, not on the file itself.
        if (!layout.getApkFile().setReadOnly()) {
            Log.w(TAG, "could not make " + layout.getApkFile()
                    + " read-only; the guest may refuse to load it");
        }
        if (!layout.isInstalled()) {
            layout.deleteRecursively();
            return new InstallOutcome(false, "APK copy is empty");
        }
        // Re-parse the copy: a truncated copy must not become a launchable app.
        ArchiveMetadata verified = readMetadata(layout.getApkFile(), packageName);
        if (verified == null || !packageName.equals(verified.packageName)) {
            layout.deleteRecursively();
            return new InstallOutcome(false, "APK copy could not be verified");
        }

        // Native code has to exist as a real file: System.loadLibrary cannot read inside an APK,
        // and the guest class loader gets this directory as its library search path. A failure is
        // not fatal - a pure-Java app needs nothing, and an app that does need it reports the
        // missing library itself instead of being rejected at install time.
        if (abi instanceof AbiSupport.AbiVerdict.Supported) {
            String supportedAbi = ((AbiSupport.AbiVerdict.Supported) abi).getAbi();
            int extracted = extractNativeLibraries(layout, supportedAbi);
            Log.i(TAG, "extracted " + extracted + " native libraries for " + supportedAbi);
        }

        String mainActivity = launcher.isEmpty() ? metadata.launchActivity : launcher;
        VirtualAppInfo app = new VirtualAppInfo(
                packageName,
                metadata.label,
                metadata.versionName,
                metadata.versionCode,
                sourceApk.getAbsolutePath(),
                userId,
                System.currentTimeMillis(),
                VirtualAppStatus.INSTALLED,
                layout.getApkFile().getAbsolutePath(),
                mainActivity,
                metadata.permissions,
                Collections.<String>emptyList(),
                VirtualAppInfo.NO_SLOT);
        Log.i(TAG, "prepared " + packageName + " (" + app.getMainActivity() + ") at "
                + app.getVirtualApkPath());
        return new InstallOutcome(true, app, "Added to ReClone");
    }

    /**
     * Copies {@code lib/<abi>/*.so} out of the installed APK into the package's lib directory.
     *
     * @return how many libraries were written
     */
    private int extractNativeLibraries(VirtualPackageLayout layout, String abi) {
        int written = 0;
        String prefix = "lib/" + abi + "/";
        try (ZipFile zip = new ZipFile(layout.getApkFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory() || !name.startsWith(prefix) || !name.endsWith(".so")) {
                    continue;
                }
                File target = new File(layout.getLibDir(), name.substring(prefix.length()));
                // Only a plain file name is taken from the archive, so a crafted entry such as
                // lib/arm64-v8a/../../x.so cannot be written outside the lib directory.
                if (!layout.getLibDir().equals(target.getParentFile())) {
                    continue;
                }
                try (InputStream input = zip.getInputStream(entry);
                     OutputStream output = new FileOutputStream(target)) {
                    copy(input, output);
                }
                written++;
            }
        } catch (Exception error) {
            Log.w(TAG, "could not extract native libraries for " + abi, error);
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

    private static String join(Set<String> values) {
        StringBuilder builder = new StringBuilder();
        for (String value : values) {
            if (builder.length() > 0) {
                builder.append(", ");
            }
            builder.append(value);
        }
        return builder.toString();
    }

    private static final class ArchiveMetadata {

        final String packageName;
        final String label;
        final String versionName;
        final long versionCode;
        final String launchActivity;
        final List<String> permissions;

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
    }
}
