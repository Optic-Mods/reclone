package io.reclone.engine.runtime.guest;

import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.content.res.Resources;
import android.os.Build;
import android.os.Environment;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.HashMap;
import java.util.Map;

import io.reclone.engine.diagnostics.Log;
import io.reclone.engine.hook.HiddenApi;
import io.reclone.engine.hook.QuietReflector;
import io.reclone.engine.hook.HookManager;
import io.reclone.engine.hook.hooks.ActivityManagerHook;
import io.reclone.engine.hook.hooks.ActivityTaskManagerHook;
import io.reclone.engine.hook.hooks.AppOpsHook;
import io.reclone.engine.hook.hooks.ContextHook;
import io.reclone.engine.hook.hooks.HandlerCallbackHook;
import io.reclone.engine.hook.hooks.InstrumentationHook;
import io.reclone.engine.hook.hooks.NativeActivityThreadFallback;
import io.reclone.engine.hook.hooks.PackageManagerHook;
import io.reclone.engine.install.GuestManifest;
import io.reclone.engine.install.VirtualPackageLayout;
import io.reclone.engine.install.VirtualStorage;
import io.reclone.engine.nativebridge.NativeCore;
import io.reclone.engine.runtime.GuestProcessContract;
import io.reclone.engine.virtual.VirtualComponentCatalog;

/**
 * Boots the virtual runtime inside a {@code :guestN} process.
 *
 * <p>Order matters and is deliberate:
 *
 * <ol>
 *   <li>hidden-API exemption — everything below reads framework internals;
 *   <li>storage rules and libc hooks — a guest {@code Application} that touches a file or loads a
 *       {@code .so} in its constructor must already be isolated;
 *   <li>classloader, resources and guest context;
 *   <li>hooks, so the first activity the framework creates is already rewritten and instrumented;
 *   <li>{@code Application.onCreate()}, which is guest code and therefore runs last.
 * </ol>
 *
 * <p>Every step is checked. When one cannot be completed the runtime reports what is degraded and
 * the process still runs, rather than pretending isolation succeeded or crashing on launch.
 */
public final class GuestRuntime implements GuestEnvironment {

    private static final String TAG = "ReCloneGuest";

    private static volatile GuestRuntime sInstance;

    private final String packageName;
    private final String hostPackageName;
    private final int userId;
    private final int slot;
    private final String apkPath;
    private final File dataDir;
    private final File deviceProtectedDir;
    private final File externalDir;
    private final List<String> splitApkPaths;

    /**
     * Lazily parsed declaration from the APK's own {@code AndroidManifest.xml}. The platform's
     * {@code getPackageArchiveInfo} drops things the guest needs at runtime — most notably the
     * {@code <meta-data>} the activity declares, which is how {@code NativeActivity} learns the
     * name of the native library to load.
     */
    private volatile GuestManifest manifest;
    private volatile boolean manifestParsed;
    private final List<String> splitNames;
    private final File libDir;
    private final ClassLoader classLoader;
    private final Resources resources;
    private final Map<String, ActivityInfo> activities;
    private final ApplicationInfo applicationInfo;
    private final String proxyActivityClassName;
    private final String launchActivityName;
    private final GuestContext context;

    private Application application;
    private volatile boolean ready;

    private GuestRuntime(String packageName,
                          String hostPackageName,
                          int userId,
                         int slot,
                         String apkPath,
                         File dataDir,
                         File deviceProtectedDir,
                         File externalDir,
                         List<String> splitApkPaths,
                         List<String> splitNames,
                         File libDir,
                         ClassLoader classLoader,
                         Resources resources,
                         Map<String, ActivityInfo> activities,
                         ApplicationInfo applicationInfo,
                         String launchActivityName,
                         GuestContext context) {
        this.packageName = packageName;
        this.hostPackageName = hostPackageName;
        this.userId = userId;
        this.slot = slot;
        this.apkPath = apkPath;
        this.dataDir = dataDir;
        this.deviceProtectedDir = deviceProtectedDir;
        this.externalDir = externalDir;
        this.splitApkPaths = Collections.unmodifiableList(new ArrayList<>(splitApkPaths));
        this.splitNames = Collections.unmodifiableList(new ArrayList<>(splitNames));
        this.libDir = libDir;
        this.classLoader = classLoader;
        this.resources = resources;
        this.activities = activities;
        this.applicationInfo = applicationInfo;
        this.launchActivityName = launchActivityName;
        this.context = context;
        this.proxyActivityClassName = VirtualComponentCatalog.INSTANCE.activityClassName(slot);
    }

    /** The runtime of this process, or {@code null} before bootstrap. */
    public static GuestRuntime get() {
        return sInstance;
    }

    public static boolean isBootstrapped() {
        GuestRuntime runtime = sInstance;
        return runtime != null && runtime.ready;
    }

    /**
     * Boots the runtime for the package described by {@code payload}.
     *
     * @return the runtime, or {@code null} when the payload is unusable or bootstrapping failed;
     *         the caller reports the failure instead of starting an unisolated process
     */
    public static GuestRuntime bootstrap(Context hostContext, Intent payload) {
        // First statement in the guest process's engine code: from here on every failure below is
        // written to the shared log the host's Debug tab reads. No uncaught-exception handler is
        // installed — the virtualized app may set its own, and replacing it would break its crash
        // reporting. Failures are caught explicitly instead.
        Log.install(hostContext);
        Log.i(TAG, "bootstrap requested in " + Log.processName());

        // Load the native core first and apply the hidden-API exemption before anything below
        // reflects into the framework. This must run from a normal JNI call (not from JNI_OnLoad,
        // see the note there): the exemption call re-enters ART and deadlocks if it happens while
        // the library is still loading. Everything after this line runs unrestricted.
        int hiddenApi = io.reclone.engine.hook.HiddenApi.prepareCode();
        if (hiddenApi != NativeCore.HIDDEN_API_OK) {
            // Report both steps and the real cause. "nativeAvailable=false" alone could not tell a
            // missing library apart from one ART rejected because JNI_OnLoad returned JNI_ERR,
            // which is what this line used to hide on every launch.
            String reason = NativeCore.unavailableReason();
            Log.w(TAG, "hidden-API exemption status " + hiddenApi + " (degraded)"
                    + " nativeAvailable=" + NativeCore.isAvailable()
                    + " nativeRegistered=" + NativeCore.isRegistered()
                    + (reason == null ? "" : " nativeError=" + reason));
        }
        if (payload == null) {
            Log.w(TAG, "bootstrap without a payload");
            return null;
        }
        String packageName = payload.getStringExtra(GuestProcessContract.EXTRA_PACKAGE_NAME);
        String hostPackageName = hostContext.getPackageName();
        String apkPath = payload.getStringExtra(GuestProcessContract.EXTRA_APK_PATH);
        int userId = payload.getIntExtra(GuestProcessContract.EXTRA_USER_ID, 0);
        int slot = payload.getIntExtra(GuestProcessContract.EXTRA_SLOT_INDEX, -1);

        if (packageName == null || apkPath == null || slot < 0) {
            Log.w(TAG, "bootstrap payload is incomplete");
            return null;
        }
        if (!new File(apkPath).isFile()) {
            Log.w(TAG, "virtual APK is missing: " + apkPath);
            return null;
        }

        // Seed the guest's permission table before anything else can ask. Without this a
        // permission the user granted in an earlier session would read as denied until the guest
        // happened to request it again, which is why cloned apps used to "forget" their grants.
        seedPermissions(payload);

        try {
            // Derive from the installed package directory rather than a separate tree: the
            // installer writes base.apk and the extracted native libraries side by side, so the
            // guest must look for them exactly where they were installed.
            File baseDir = new File(apkPath).getParentFile();
            if (baseDir == null) {
                Log.w(TAG, "virtual APK has no parent directory: " + apkPath);
                return null;
            }
            // Split APKs travel with the payload. A modern APK set keeps its config resources and
            // often its native libraries in a split, so loading only base.apk is why such an app
            // "opens and then dies" with Resources$NotFound / UnsatisfiedLinkError.
            List<String> splitApkPaths = stringList(payload,
                    GuestProcessContract.EXTRA_SPLIT_APKS);
            List<String> splitNames = stringList(payload,
                    GuestProcessContract.EXTRA_SPLIT_NAMES);

            // Package-shaped data directory, exactly like BlackBox's BEnvironment:
            // <root>/data/user/<uid>/<pkg>, with files/cache/databases/lib inside it.
            File apkFile = new File(apkPath);
            File dataDir = resolveDir(
                    payload.getStringExtra(GuestProcessContract.EXTRA_DATA_DIR),
                    VirtualPackageLayout.dataDirFor(apkFile, userId, packageName));
            if (dataDir == null) {
                // An install that has not been migrated into the current layout yet keeps its data
                // beside the APK; launching with that is better than refusing to start.
                dataDir = new File(baseDir, "data");
                Log.w(TAG, "APK is not in the current layout; using " + dataDir);
            }
            File deviceProtectedDir = VirtualPackageLayout.deDataDirFor(
                    apkFile, userId, packageName);
            if (deviceProtectedDir == null) {
                deviceProtectedDir = new File(dataDir, "device_protected");
            }
            File filesDir = new File(dataDir, "files");
            File libDir = new File(baseDir, "lib");
            // Emulated external storage lives in the host's app-specific external directory, one
            // subtree per virtual user, and keeps the guest's own path below it. The payload
            // carries the path the host resolved, but the guest can derive the identical path
            // itself, so a launch never depends on it.
            File externalRoot = VirtualStorage.hostExternalRoot(hostContext);
            int emulatedUser = VirtualStorage.emulatedUserId();
            File externalUserDir = VirtualPackageLayout.externalUserDirFor(
                    externalRoot, userId, emulatedUser);
            File externalDir = resolveDir(
                    payload.getStringExtra(GuestProcessContract.EXTRA_EXTERNAL_DIR),
                    new File(externalUserDir,
                            VirtualPackageLayout.ANDROID_DIR + "/"
                                    + VirtualPackageLayout.DATA_DIR + "/" + packageName));
            File externalObbDir = new File(externalUserDir,
                    VirtualPackageLayout.ANDROID_DIR + "/"
                            + VirtualPackageLayout.OBB_DIR + "/" + packageName);
            filesDir.mkdirs();
            libDir.mkdirs();
            externalDir.mkdirs();
            externalObbDir.mkdirs();
            deviceProtectedDir.mkdirs();

            List<File> archives = new ArrayList<>();
            archives.add(apkFile);
            for (String split : splitApkPaths) {
                File splitFile = new File(split);
                if (splitFile.isFile()) {
                    archives.add(splitFile);
                } else {
                    Log.w(TAG, "a split APK of " + packageName + " is missing: " + split);
                }
            }
            ensureNativeLibraries(archives, libDir);

            applyNativeIsolation(hostContext, packageName, userId, apkFile, dataDir,
                    deviceProtectedDir, filesDir, libDir, externalDir, externalObbDir);

            // ART refuses to open a dex from a writable file. The installer already marks the copy
            // read-only, but apps installed by an earlier build still have a writable one on disk,
            // so repair it here rather than failing with a SecurityException from the loader.
            if (apkFile.canWrite() && !apkFile.setReadOnly()) {
                Log.w(TAG, "virtual APK is writable and could not be made read-only: " + apkPath
                        + "; reinstall the app to repair it");
                return null;
            }

            // The library search path is what lets the guest's own .so files resolve. Without it
            // System.loadLibrary falls back to the host's nativeLibraryDir and every app that
            // ships native code dies with UnsatisfiedLinkError (libc++_shared.so, MMKV, ...).
            //
            // Guest-first lookup matters as much: the parent has to be the host's loader (the
            // process runs the host app and engine code), and a stock PathClassLoader would then
            // answer an obfuscated guest class such as V1.a with the host's own class of that name.
            ClassLoader classLoader = new GuestClassLoader(dexPath(apkPath, splitApkPaths),
                    libDir.getAbsolutePath(), GuestRuntime.class.getClassLoader());
            Resources resources = buildResources(hostContext, codePaths(apkPath, splitApkPaths));

            PackageInfo archive = hostContext.getPackageManager().getPackageArchiveInfo(
                    apkPath, PackageManager.GET_ACTIVITIES | PackageManager.GET_META_DATA);
            if (archive == null || archive.applicationInfo == null) {
                Log.w(TAG, "cannot parse the virtual APK: " + apkPath);
                return null;
            }

            ApplicationInfo applicationInfo = archive.applicationInfo;
            // The framework creates a second Application in this process when the guest activity
            // starts and Android 14's NetworkSecurityConfigProvider.handleNewApplication() then
            // compares its manifest config with the host's process-wide default. A guest config
            // with per-domain rules plus a different cleartext default (for example a guest
            // target SDK of 28 against the host's 35) throws "Found multiple conflicting
            // per-domain rules" before the activity can be instantiated. A guest cannot own a
            // process-wide network policy in the first place: drop its rules so the host default
            // stays authoritative.
            clearNetworkSecurityConfig(applicationInfo);
            applicationInfo.sourceDir = apkPath;
            applicationInfo.publicSourceDir = apkPath;
            applicationInfo.dataDir = dataDir.getAbsolutePath();
            applicationInfo.deviceProtectedDataDir = deviceProtectedDir.getAbsolutePath();
            applicationInfo.nativeLibraryDir = libDir.getAbsolutePath();
            // The archive parser drops <meta-data> when the platform decides not to hand it over,
            // and the guest's own declaration is authoritative for things like
            // android.app.lib_name. Fill it in when the platform left it empty, never overwrite.
            if (applicationInfo.metaData == null || applicationInfo.metaData.isEmpty()) {
                GuestManifest declared = GuestManifest.read(new File(apkPath));
                if (declared != null) {
                    applicationInfo.metaData = declared.applicationMetaData();
                }
            }
            if (!splitApkPaths.isEmpty()) {
                // Without these the framework treats the app as base-only: split dex files and
                // split resources are never looked up, which is the classic "install looks fine,
                // app dies on the first screen" failure for a Play-style APK set.
                applicationInfo.splitSourceDirs = splitApkPaths.toArray(new String[0]);
                if (splitNames.size() == splitApkPaths.size()) {
                    applicationInfo.splitNames = splitNames.toArray(new String[0]);
                }
            }
            applicationInfo.className = applicationInfo.className != null
                    ? applicationInfo.className
                    : Application.class.getName();

            Map<String, ActivityInfo> activities = new HashMap<>();
            if (archive.activities != null) {
                for (ActivityInfo info : archive.activities) {
                    info.applicationInfo = applicationInfo;
                    activities.put(info.name, info);
                }
            }

            GuestContext guestContext = new GuestContext(hostContext, resources, packageName,
                    applicationInfo, classLoader, dataDir, externalDir);

            GuestRuntime runtime = new GuestRuntime(packageName, hostPackageName, userId, slot,
                    apkPath, dataDir,
                    deviceProtectedDir, externalDir, splitApkPaths, splitNames, libDir,
                    classLoader, resources, Collections.unmodifiableMap(activities),
                    applicationInfo,
                    payload.getStringExtra(GuestProcessContract.EXTRA_MAIN_ACTIVITY),
                    guestContext);

            GuestEnvironment.Holder.set(runtime);
            // Published before hooks install: AppOpsHook resolves the guest context through
            // GuestRuntime.get(), so assigning the singleton afterwards would make it a no-op.
            sInstance = runtime;
            runtime.installHooks();
            // Must run before any guest code: WebView refuses the second process that opens the
            // same data directory, and the host process already owns the default one.
            isolateWebView(packageName, userId);
            runtime.createApplication(guestContext);
            runtime.ready = true;

            Log.i(TAG, "guest ready: " + packageName + " (slot " + slot + ", "
                    + activities.size() + " activities"
                    + (splitApkPaths.isEmpty() ? "" : ", " + splitApkPaths.size() + " splits")
                    + ")");
            return runtime;
        } catch (Throwable error) {
            Log.e(TAG, "bootstrap failed for " + packageName, error);
            GuestEnvironment.Holder.clear();
            return null;
        }
    }

    /**
     * Drops the guest's `android:networkSecurityConfig` reference.
     *
     * <p>{@code ApplicationInfo.networkSecurityConfigRes} exists in the framework but not in the
     * SDK stubs, and on a device where the hidden-API exemption could not be installed (API 34
     * reports "all exemption paths failed") reflection cannot even see the field. That is not
     * fatal: the value only matters when the guest Application is created through the framework's
     * {@code LoadedApk}, which the engine does not do. Logged at debug level so a normal launch
     * does not look broken.
     */
    private static void clearNetworkSecurityConfig(ApplicationInfo info) {
        for (Class<?> type = ApplicationInfo.class;
             type != null;
             type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField("networkSecurityConfigRes");
                field.setAccessible(true);
                field.setInt(info, 0);
                return;
            } catch (NoSuchFieldException missing) {
                // Try the superclass; the field has never moved, but a vendor build might.
            } catch (Throwable blocked) {
                Log.d(TAG, "networkSecurityConfigRes is not reachable on this build: " + blocked);
                return;
            }
        }
        Log.d(TAG, "networkSecurityConfigRes not found; the guest keeps its declared config");
    }

    /**
     * Pushes storage rules and installs the native hooks.
     *
     * <p>The rules make the guest-visible paths resolve into this package's private directory,
     * which is what actually separates two virtual apps from each other and from the host.
     */
    private static void applyNativeIsolation(Context hostContext,
                                             String packageName,
                                             int userId,
                                             File apkFile,
                                             File dataDir,
                                             File deviceProtectedDir,
                                             File filesDir,
                                             File libDir,
                                             File externalDir,
                                             File externalObbDir) {
        // Already applied in bootstrap (and reported there); this only reads the cached status.
        io.reclone.engine.hook.HiddenApi.prepareCode();

        File procDir = new File(filesDir, "proc");
        procDir.mkdirs();
        File maps = new File(procDir, "maps");
        File cmdline = new File(procDir, "cmdline");
        writeSanitisedMaps(maps, hostContext.getPackageName());
        writeCmdline(cmdline, packageName);

        String dataRoot = dataDir.getAbsolutePath();
        String deRoot = deviceProtectedDir.getAbsolutePath();
        File apkDir = apkFile.getParentFile();
        String apkRoot = apkDir == null ? null : apkDir.getAbsolutePath();
        // A device whose host runs in a secondary profile reports /storage/emulated/10, and app
        // code hardcodes both that and 0; every alias has to reach the same subtree.
        String emulated = Environment.getExternalStorageDirectory().getAbsolutePath();

        NativeCore.addIoRule("/data/data/" + packageName, dataRoot);
        NativeCore.addIoRule("/data/user/" + userId + "/" + packageName, dataRoot);
        // User 0 is hard-coded by a lot of app code even when the guest runs in another profile.
        NativeCore.addIoRule("/data/user/0/" + packageName, dataRoot);
        NativeCore.addIoRule("/data/user_de/" + userId + "/" + packageName, deRoot);
        NativeCore.addIoRule("/data/user_de/0/" + packageName, deRoot);
        if (apkRoot != null) {
            NativeCore.addIoRule("/data/app/" + packageName, apkRoot);
        }
        // Android/data and Android/obb are separate trees on a real device, so they get separate
        // targets; mapping both onto one directory makes an app that writes to both clobber them.
        // Every hardcoded root (/sdcard, /mnt/sdcard, /storage/self/primary, the device's real
        // emulated user) comes from one table, so a path can never get two different targets.
        File externalUserDir = externalUserDirOf(externalDir);
        Map<String, File> externalRules = VirtualPackageLayout.externalRules(
                packageName,
                VirtualStorage.emulatedUserId(),
                externalUserDir,
                emulated);
        for (Map.Entry<String, File> rule : externalRules.entrySet()) {
            NativeCore.addIoRule(rule.getKey(), rule.getValue().getAbsolutePath());
        }

        // The whole emulated storage root now belongs to the guest, so the sandbox has to exist
        // before the guest asks for it: an app that lists /sdcard/DCIM must get an empty
        // directory, not a failed listing.
        prepareExternalSandbox(externalUserDir);

        // The host's own directories must never be rewritten, or the engine would isolate itself.
        // The redirect targets are whitelisted too, so a guest path that resolves into the guest's
        // own sandbox is not rewritten a second time.
        addHostExternalWhitelists(hostContext);
        NativeCore.addIoWhitelist(hostContext.getFilesDir().getAbsolutePath());
        NativeCore.addIoWhitelist(hostContext.getCacheDir().getAbsolutePath());
        NativeCore.addIoWhitelist(hostContext.getPackageCodePath());
        NativeCore.addIoWhitelist(dataRoot);
        NativeCore.addIoWhitelist(filesDir.getAbsolutePath());
        NativeCore.addIoWhitelist(deRoot);
        // Only *this* user's sandbox, never the shared `virtual/` root: a guest that spells out
        // another user's sandbox path must be redirected back into its own tree, not handed it.
        NativeCore.addIoWhitelist(externalUserDir.getAbsolutePath());
        NativeCore.addIoWhitelist(procDir.getAbsolutePath());
        if (apkRoot != null) {
            NativeCore.addIoWhitelist(apkRoot);
        }

        NativeCore.setProcRedirects(maps.getAbsolutePath(), cmdline.getAbsolutePath());

        int ioHooks = NativeCore.installIoHooks();
        if (ioHooks == 0) {
            Log.w(TAG, "storage isolation unavailable: libc hooks could not be installed");
        }
        NativeCore.installNativeLoadHook(libDir.getAbsolutePath());
    }

    /**
     * Gives this guest process its own WebView data directory.
     *
     * <p>WebView refuses a second process that opens the same data directory ("Using WebView from
     * more than one process at once with the same data directory is not supported") and crashes the
     * app. The host process already owns the default one, so every guest needs its own suffix;
     * BlackBox makes the same call in {@code BActivityThread.handleBindApplication}.
     */
    private static void isolateWebView(String packageName, int userId) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return;
        }
        try {
            String processName = android.app.Application.getProcessName();
            String suffix = userId + ":" + packageName + ":" + processName;
            android.webkit.WebView.setDataDirectorySuffix(suffix);
            Log.i(TAG, "WebView data directory: " + suffix);
        } catch (Throwable error) {
            // Not fatal: an app without a WebView never needs it.
            Log.w(TAG, "could not isolate the WebView data directory", error);
        }
    }

    /** Reads a string-array extra, tolerating absence and null entries. */
    private static List<String> stringList(Intent payload, String key) {
        try {
            ArrayList<String> values = payload.getStringArrayListExtra(key);
            if (values == null || values.isEmpty()) {
                return Collections.emptyList();
            }
            List<String> out = new ArrayList<>(values.size());
            for (String value : values) {
                if (value != null && !value.isEmpty()) {
                    out.add(value);
                }
            }
            return out;
        } catch (Throwable error) {
            return Collections.emptyList();
        }
    }

    /** Payload value first (authoritative), derivation from the APK path second. */
    private static File resolveDir(String fromPayload, File derived) {
        if (fromPayload != null && !fromPayload.isEmpty()) {
            return new File(fromPayload);
        }
        return derived;
    }

    /**
     * Creates the guest's sandbox roots up front.
     *
     * A guest that lists `/sdcard/DCIM` should see an empty directory rather than a failed
     * listing, and the first write into a top-level directory must not be what creates it.
     */
    private static void prepareExternalSandbox(File sandbox) {
        String[] directories = {
                "DCIM",
                "Pictures",
                "Movies",
                "Music",
                "Documents",
                "Download",
                "Android/data",
                "Android/obb",
                "Android/media",
        };
        sandbox.mkdirs();
        for (String directory : directories) {
            new File(sandbox, directory).mkdirs();
        }
    }

    /**
     * Whitelists the host's own external directories.
     *
     * The entire emulated storage root is redirected into the guest sandbox, so without this the
     * engine's own external files — and the sandbox itself, which lives under
     * `Android/data/<host>/` — would be rewritten a second time.
     */
    private static void addHostExternalWhitelists(Context hostContext) {
        // Deliberately not the whole `Android/data/<host>` directory: the virtual tree of every
        // user lives below it, and whitelisting the parent would hand each guest the others.
        File hostFiles = hostContext.getExternalFilesDir(null);
        if (hostFiles != null) {
            NativeCore.addIoWhitelist(hostFiles.getAbsolutePath());
        }
        File hostCache = hostContext.getExternalCacheDir();
        if (hostCache != null) {
            NativeCore.addIoWhitelist(hostCache.getAbsolutePath());
        }
        File hostObb = hostContext.getObbDir();
        if (hostObb != null) {
            NativeCore.addIoWhitelist(hostObb.getAbsolutePath());
        }
    }

    /**
     * The `<ext>/virtual/&lt;uid&gt;/storage/emulated/&lt;n&gt;` root above a guest's
     * `Android/data/&lt;pkg&gt;` directory, so the same directory tree feeds every path alias.
     */
    private static File externalUserDirOf(File externalDir) {
        File data = externalDir.getParentFile();
        File android = data == null ? null : data.getParentFile();
        File user = android == null ? null : android.getParentFile();
        return user == null ? externalDir : user;
    }

    /** Colon-separated dex path: base first, then every split. */
    private static String dexPath(String apkPath, List<String> splits) {
        StringBuilder out = new StringBuilder(apkPath);
        for (String split : splits) {
            out.append(File.pathSeparator).append(split);
        }
        return out.toString();
    }

    /** Every APK of the set, base first, for the resource manager. */
    private static List<File> codePaths(String apkPath, List<String> splits) {
        List<File> out = new ArrayList<>(splits.size() + 1);
        out.add(new File(apkPath));
        for (String split : splits) {
            out.add(new File(split));
        }
        return out;
    }

    /** Writes a copy of {@code /proc/self/maps} without the host's own mappings. */
    private static void writeSanitisedMaps(File target, String hostPackage) {
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/maps"));
             OutputStreamWriter writer = new OutputStreamWriter(new FileOutputStream(target))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.contains(hostPackage) || line.contains("libreclone")) {
                    continue;
                }
                writer.write(line);
                writer.write('\n');
            }
        } catch (Throwable error) {
            Log.w(TAG, "cannot sanitise /proc/self/maps", error);
        }
    }

    private static void writeCmdline(File target, String packageName) {
        try (OutputStreamWriter writer = new OutputStreamWriter(new FileOutputStream(target))) {
            writer.write(packageName);
            writer.write('\u0000');
        } catch (Throwable error) {
            Log.w(TAG, "cannot write the cmdline redirect", error);
        }
    }

    /**
     * Applies the host's permission decisions to this process's guest table.
     *
     * The payload only ever carries permissions the host itself holds and the user granted to
     * this virtual app, so seeding is additive: an absent permission stays denied, which is the
     * safe default enforced by {@link GuestPermissionState}.
     */
    private static void seedPermissions(Intent payload) {
        try {
            java.util.ArrayList<String> granted =
                    payload.getStringArrayListExtra(GuestProcessContract.EXTRA_GRANTED_PERMISSIONS);
            if (granted == null || granted.isEmpty()) {
                Log.i(TAG, "no pre-granted permissions for this launch");
                return;
            }
            Map<String, Boolean> decisions = new HashMap<>();
            for (String permission : granted) {
                if (permission != null && !permission.isEmpty()) {
                    decisions.put(permission, Boolean.TRUE);
                }
            }
            GuestPermissionState.seed(decisions);
            Log.i(TAG, "seeded " + decisions.size() + " granted permission(s)");
        } catch (Throwable error) {
            Log.w(TAG, "cannot seed permission decisions", error);
        }
    }

    /**
     * Extracts the APK's native libraries when the install left none behind.
     *
     * <p>An app installed by an earlier build has an empty lib directory, and its native code then
     * dies with {@code UnsatisfiedLinkError}. Re-extracting here means such an app starts working
     * on its next launch instead of staying broken until the user re-adds it.
     */
    private static void ensureNativeLibraries(List<File> archives, File libDir) {
        String[] existing = libDir.list();
        if (existing != null && existing.length > 0) {
            return;
        }
        // Every archive is tried: an ABI split is where `lib/<abi>/*.so` usually lives, while the
        // base APK may carry none at all.
        for (File apk : archives) {
            try (ZipFile zip = new ZipFile(apk)) {
                // Prefer the device's own ABI order, mirroring how the platform loader picks one.
                for (String abi : Build.SUPPORTED_ABIS) {
                    if (extractAbi(zip, abi, libDir) > 0) {
                        Log.i(TAG, "extracted native libraries for " + abi
                                + " from " + apk.getName());
                        return;
                    }
                }
            } catch (Throwable error) {
                // A pure-Java app needs nothing here; one that does reports the missing library.
                Log.w(TAG, "could not extract native libraries from " + apk, error);
            }
        }
    }

    /** @return how many libraries of {@code abi} were written */
    private static int extractAbi(ZipFile zip, String abi, File libDir) throws IOException {
        int written = 0;
        String prefix = "lib/" + abi + "/";
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            String name = entry.getName();
            if (entry.isDirectory() || !name.startsWith(prefix) || !name.endsWith(".so")) {
                continue;
            }
            String fileName = name.substring(prefix.length());
            if (fileName.indexOf('/') >= 0) {
                // A nested entry could point outside the lib directory; only plain names are kept.
                continue;
            }
            try (InputStream input = zip.getInputStream(entry);
                 OutputStream output = new FileOutputStream(new File(libDir, fileName))) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = input.read(buffer)) > 0) {
                    output.write(buffer, 0, read);
                }
            }
            written++;
        }
        return written;
    }

    /**
     * Builds the guest {@link Resources} over the whole APK set.
     *
     * <p>Every split has to be added to the same {@code AssetManager}: config splits carry the
     * density/locale resources and feature splits carry their own. A split that the platform
     * refuses is reported and skipped, because a missing split degrades one resource table while
     * aborting the launch would take the whole app down.
     */
    private static Resources buildResources(Context hostContext, List<File> codePaths)
            throws Exception {
        AssetManager assets = AssetManager.class.getDeclaredConstructor().newInstance();
        Method addAssetPath = AssetManager.class.getDeclaredMethod("addAssetPath", String.class);
        addAssetPath.setAccessible(true);
        boolean baseAccepted = false;
        for (int index = 0; index < codePaths.size(); index++) {
            File codePath = codePaths.get(index);
            boolean accepted;
            try {
                Object added = addAssetPath.invoke(assets, codePath.getAbsolutePath());
                accepted = !(added instanceof Integer) || (Integer) added != 0;
            } catch (Throwable error) {
                Log.w(TAG, "AssetManager rejected " + codePath, error);
                accepted = false;
            }
            if (!accepted) {
                if (index == 0) {
                    // The base APK is the one that cannot be skipped.
                    throw new IllegalStateException("AssetManager rejected " + codePath);
                }
                // A split that the platform refuses degrades one resource table; aborting the whole
                // launch would take the app down instead.
                Log.w(TAG, "split rejected by AssetManager: " + codePath);
                continue;
            }
            if (index == 0) {
                baseAccepted = true;
            }
        }
        if (!baseAccepted) {
            throw new IllegalStateException("AssetManager rejected " + codePaths);
        }
        Resources hostResources = hostContext.getResources();
        return new Resources(assets, hostResources.getDisplayMetrics(),
                hostResources.getConfiguration());
    }

    /**
     * Makes the guest {@code Application} the process's application.
     *
     * <p>{@code ActivityThread.mInitialApplication} is what
     * {@code ActivityThread.currentApplication()} returns, and {@code LoadedApk.mApplication} is
     * what {@code ContextImpl.getApplicationContext()} returns for any framework-created context
     * in this process. Left alone, both hand guest code the host's {@code Application} — an
     * {@code AndroidViewModel} built from it then dies with
     * "ReCloneApplication cannot be cast to &lt;guest app class&gt;".
     *
     * <p>A guest process hosts exactly one virtual package, so replacing the process-wide value is
     * correct here rather than a leak between guests.
     */
    private void bindProcessApplication(Application guestApplication) {
        Class<?> activityThreadClass = QuietReflector.findClass("android.app.ActivityThread");
        Object activityThread = activityThreadClass == null ? null
                : QuietReflector.callStatic(activityThreadClass, "currentActivityThread");
        if (activityThread == null) {
            Log.w(TAG, "no ActivityThread; the guest Application stays private to the guest context");
            return;
        }
        boolean initial = QuietReflector.setField(activityThread, "mInitialApplication",
                guestApplication);
        Object boundApplication = QuietReflector.getField(activityThread, "mBoundApplication");
        Object loadedApk = boundApplication == null ? null
                : QuietReflector.getField(boundApplication, "info");
        boolean apk = false;
        if (loadedApk != null) {
            apk = QuietReflector.setField(loadedApk, "mApplication", guestApplication);
        }
        if (!initial && !apk) {
            Log.w(TAG, "cannot bind the guest Application to the process"
                    + " (hidden-API reflection refused)");
        }
    }

    private void installHooks() {
        HookManager manager = HookManager.get();
        InstrumentationHook instrumentationHook = new InstrumentationHook();
        HandlerCallbackHook handlerHook = new HandlerCallbackHook();

        // ActivityThread first, entirely through JNI. The two Java hooks write the same fields via
        // hidden-API reflection, which is exactly what gets refused on a hardened device; making
        // the native installer primary means the launch rewrite no longer depends on it. The Java
        // hooks stay as the fallback for builds whose native core is unavailable.
        //
        // prepare() must run first: the native installer needs the real GuestInstrumentation
        // instance to write, and building it here means the Java fallback below reuses it instead
        // of copying the original's state onto a second one.
        Instrumentation guestInstrumentation = instrumentationHook.prepare();
        int nativeMask = NativeActivityThreadFallback.install(guestInstrumentation);
        boolean handlerDone =
                (nativeMask & NativeCore.ACTIVITY_THREAD_CALLBACK) != 0;
        boolean instrumentationDone =
                (nativeMask & NativeCore.ACTIVITY_THREAD_INSTRUMENTATION) != 0;

        manager.add(new ContextHook());
        if (!instrumentationDone) {
            manager.add(instrumentationHook);
        }
        if (!handlerDone) {
            manager.add(handlerHook);
        }
        // Permission hooks come last: they need the guest context (for app-ops) and they answer
        // from decisions the host has already recorded.
        manager.add(new PackageManagerHook());
        manager.add(new ActivityManagerHook());
        // API 29+ routes every activity start through ActivityTaskManager, a different singleton
        // from the IActivityManager one above; without this, in-guest starts escape to the real
        // installed package.
        manager.add(new ActivityTaskManagerHook());
        manager.add(new AppOpsHook());
        manager.installAll(Build.VERSION.SDK_INT);
        Log.i(TAG, "hooks active: " + manager.installedCount()
                + ", unavailable: " + manager.failedCount());
        Log.i(TAG, "activity thread: native mask " + nativeMask
                + (handlerDone && instrumentationDone ? " (fully native)" : " (java assist)"));

        boolean handlerReady = handlerDone || handlerHook.isInstalled();
        boolean instrumentationReady = instrumentationDone || instrumentationHook.isInstalled();
        if (!handlerReady || !instrumentationReady) {
            Log.w(TAG, "activity-thread hook incomplete (handler=" + handlerReady
                    + ", instrumentation=" + instrumentationReady
                    + "); proxy launches will not be rewritten");
        }
    }

    private void createApplication(GuestContext guestContext) {
        try {
            Class<?> applicationClass = Class.forName(applicationInfo.className, true, classLoader);
            application = (Application) applicationClass.getDeclaredConstructor().newInstance();

            // The guest Application has to be the answer to getApplicationContext() before its own
            // onCreate() runs: plenty of apps resolve themselves during startup.
            guestContext.setGuestApplication(application);

            Method attachBaseContext = android.content.ContextWrapper.class
                    .getDeclaredMethod("attachBaseContext", Context.class);
            attachBaseContext.setAccessible(true);
            attachBaseContext.invoke(application, guestContext);

            bindProcessApplication(application);
            application.onCreate();
            Log.i(TAG, "guest Application created: " + applicationInfo.className);
        } catch (Throwable error) {
            // A guest Application that cannot be created must not prevent the activity from
            // starting; the app may simply not need one.
            Log.w(TAG, "guest Application could not be created", error);
        }
    }

    @Override
    public boolean isReady() {
        return ready;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Falls back to a declared activity when the installer could not identify a launch entry
     * point, so a bare tap still opens something rather than failing the rewrite.
     */
    @Override
    public String launchActivityClassName() {
        if (launchActivityName != null && !launchActivityName.isEmpty()
                && activities.containsKey(launchActivityName)) {
            return launchActivityName;
        }
        for (String name : activities.keySet()) {
            return name;
        }
        return null;
    }

    @Override
    public String packageName() {
        return packageName;
    }

    @Override
    public String hostPackageName() {
        return hostPackageName;
    }

    @Override
    public ClassLoader classLoader() {
        return classLoader;
    }

    @Override
    public Resources resources() {
        return resources;
    }

    @Override
    public ActivityInfo activityInfoFor(String className) {
        ActivityInfo info = className != null ? activities.get(className) : null;
        if (info != null) {
            applyDeclaredMetaData(info);
        }
        return info;
    }

    @Override
    public GuestManifest manifest() {
        if (!manifestParsed) {
            manifest = GuestManifest.read(new File(apkPath));
            manifestParsed = true;
            if (manifest == null) {
                Log.w(TAG, "could not parse the guest manifest; declared meta-data is unavailable");
            }
        }
        return manifest;
    }

    /**
     * Restores the {@code <meta-data>} the guest declared for an activity. The platform's
     * archive scan is not guaranteed to carry it, and without it {@code NativeActivity} cannot
     * resolve {@code android.app.lib_name} and falls back to {@code libmain.so}.
     */
    private void applyDeclaredMetaData(ActivityInfo info) {
        if (info.metaData != null && !info.metaData.isEmpty()) {
            return;
        }
        GuestManifest.Activity declared = declaredActivity(info.name);
        if (declared == null || declared.metaData.isEmpty()) {
            return;
        }
        info.metaData = new android.os.Bundle(declared.metaData);
    }

    /** Looks up a guest activity by class name, tolerating relative names such as {@code .Main}. */
    private GuestManifest.Activity declaredActivity(String className) {
        GuestManifest declared = manifest();
        if (declared == null || className == null) {
            return null;
        }
        GuestManifest.Activity found = declared.activity(className);
        if (found != null) {
            return found;
        }
        return declared.activity(packageNameForClass(className));
    }

    private String packageNameForClass(String className) {
        if (className.startsWith(".")) {
            return packageName + className;
        }
        return className.indexOf('.') < 0 ? packageName + "." + className : className;
    }

    @Override
    public int themeResource() {
        return applicationInfo != null ? applicationInfo.theme : 0;
    }

    @Override
    public String proxyActivityClassName() {
        return proxyActivityClassName;
    }

    @Override
    public boolean isProxyComponent(android.content.ComponentName component) {
        if (component == null || !hostPackageName.equals(component.getPackageName())) {
            return false;
        }
        String className = component.getClassName();
        // The per-slot proxy hosts the launch from the host, and the spares host the activities
        // the guest starts for itself; both are "our" components and must be rewritten the same
        // way, or a redirected start would reach the process and be finished as un-rewritten.
        return proxyActivityClassName.equals(className)
                || io.reclone.engine.virtual.VirtualComponentCatalog.INSTANCE
                        .isPendingActivity(className);
    }

    public int slot() {
        return slot;
    }

    public int userId() {
        return userId;
    }

    public String apkPath() {
        return apkPath;
    }

    public File dataDir() {
        return dataDir;
    }

    public File libDir() {
        return libDir;
    }

    public Application application() {
        return application;
    }

    @Override
    public android.content.Context guestContext() {
        return context;
    }

    @Override
    public Application guestApplication() {
        return application;
    }

    public GuestContext context() {
        return context;
    }

    /** Human-readable state for logs and the engine-status screen. */
    public String describe() {
        return packageName + " [slot " + slot + "] hiddenApi=" + HiddenApi.status()
                + " ioRules=" + NativeCore.ioRuleCount()
                + " ioHooks=" + NativeCore.ioHookCount()
                + " nativeLoad=" + NativeCore.isNativeLoadHooked();
    }
}
