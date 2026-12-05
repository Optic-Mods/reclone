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

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.HashMap;
import java.util.Map;

import dalvik.system.PathClassLoader;
import io.reclone.engine.diagnostics.Log;
import io.reclone.engine.hook.HiddenApi;
import io.reclone.engine.hook.HookManager;
import io.reclone.engine.hook.hooks.ActivityManagerHook;
import io.reclone.engine.hook.hooks.AppOpsHook;
import io.reclone.engine.hook.hooks.ContextHook;
import io.reclone.engine.hook.hooks.HandlerCallbackHook;
import io.reclone.engine.hook.hooks.InstrumentationHook;
import io.reclone.engine.hook.hooks.NativeActivityThreadFallback;
import io.reclone.engine.hook.hooks.PackageManagerHook;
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
    private final int userId;
    private final int slot;
    private final String apkPath;
    private final File dataDir;
    private final File externalDir;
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
                         int userId,
                         int slot,
                         String apkPath,
                         File dataDir,
                         File externalDir,
                         File libDir,
                         ClassLoader classLoader,
                         Resources resources,
                         Map<String, ActivityInfo> activities,
                         ApplicationInfo applicationInfo,
                         String launchActivityName,
                         GuestContext context) {
        this.packageName = packageName;
        this.userId = userId;
        this.slot = slot;
        this.apkPath = apkPath;
        this.dataDir = dataDir;
        this.externalDir = externalDir;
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
        int hiddenApi = NativeCore.prepareHiddenApi();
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
            File filesDir = new File(baseDir, "data");
            File libDir = new File(baseDir, "lib");
            File externalDir = new File(baseDir, "external");
            filesDir.mkdirs();
            libDir.mkdirs();
            externalDir.mkdirs();
            ensureNativeLibraries(apkPath, libDir);

            applyNativeIsolation(hostContext, packageName, apkPath, filesDir, libDir, externalDir);

            // ART refuses to open a dex from a writable file. The installer already marks the copy
            // read-only, but apps installed by an earlier build still have a writable one on disk,
            // so repair it here rather than failing with a SecurityException from the loader.
            File apkFile = new File(apkPath);
            if (apkFile.canWrite() && !apkFile.setReadOnly()) {
                Log.w(TAG, "virtual APK is writable and could not be made read-only: " + apkPath
                        + "; reinstall the app to repair it");
                return null;
            }

            // The library search path is what lets the guest's own .so files resolve. Without it
            // System.loadLibrary falls back to the host's nativeLibraryDir and every app that
            // ships native code dies with UnsatisfiedLinkError (libc++_shared.so, MMKV, ...).
            ClassLoader classLoader = new PathClassLoader(apkPath, libDir.getAbsolutePath(),
                    GuestRuntime.class.getClassLoader());
            Resources resources = buildResources(hostContext, apkPath);

            PackageInfo archive = hostContext.getPackageManager().getPackageArchiveInfo(
                    apkPath, PackageManager.GET_ACTIVITIES | PackageManager.GET_META_DATA);
            if (archive == null || archive.applicationInfo == null) {
                Log.w(TAG, "cannot parse the virtual APK: " + apkPath);
                return null;
            }

            ApplicationInfo applicationInfo = archive.applicationInfo;
            applicationInfo.sourceDir = apkPath;
            applicationInfo.publicSourceDir = apkPath;
            applicationInfo.dataDir = filesDir.getAbsolutePath();
            applicationInfo.nativeLibraryDir = libDir.getAbsolutePath();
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
                    applicationInfo, classLoader, filesDir, externalDir);

            GuestRuntime runtime = new GuestRuntime(packageName, userId, slot, apkPath, filesDir,
                    externalDir, libDir, classLoader, resources, Collections.unmodifiableMap(activities),
                    applicationInfo,
                    payload.getStringExtra(GuestProcessContract.EXTRA_MAIN_ACTIVITY),
                    guestContext);

            GuestEnvironment.Holder.set(runtime);
            // Published before hooks install: AppOpsHook resolves the guest context through
            // GuestRuntime.get(), so assigning the singleton afterwards would make it a no-op.
            sInstance = runtime;
            runtime.installHooks();
            runtime.createApplication(guestContext);
            runtime.ready = true;

            Log.i(TAG, "guest ready: " + packageName + " (slot " + slot + ", "
                    + activities.size() + " activities)");
            return runtime;
        } catch (Throwable error) {
            Log.e(TAG, "bootstrap failed for " + packageName, error);
            GuestEnvironment.Holder.clear();
            return null;
        }
    }

    /**
     * Pushes storage rules and installs the native hooks.
     *
     * <p>The rules make the guest-visible paths resolve into this package's private directory,
     * which is what actually separates two virtual apps from each other and from the host.
     */
    private static void applyNativeIsolation(Context hostContext,
                                             String packageName,
                                             String apkPath,
                                             File filesDir,
                                             File libDir,
                                             File externalDir) {
        // Already applied in bootstrap (and reported there); this only reads the cached status.
        NativeCore.prepareHiddenApi();

        File procDir = new File(filesDir, "proc");
        procDir.mkdirs();
        File maps = new File(procDir, "maps");
        File cmdline = new File(procDir, "cmdline");
        writeSanitisedMaps(maps, hostContext.getPackageName());
        writeCmdline(cmdline, packageName);

        String dataRoot = filesDir.getAbsolutePath();
        String apkRoot = new File(apkPath).getParent();
        String externalRoot = externalDir.getAbsolutePath();

        NativeCore.addIoRule("/data/data/" + packageName, dataRoot);
        NativeCore.addIoRule("/data/user/0/" + packageName, dataRoot);
        NativeCore.addIoRule("/data/user_de/0/" + packageName, dataRoot);
        if (apkRoot != null) {
            NativeCore.addIoRule("/data/app/" + packageName, apkRoot);
        }
        NativeCore.addIoRule("/storage/emulated/0/Android/data/" + packageName, externalRoot);
        NativeCore.addIoRule("/storage/emulated/0/Android/obb/" + packageName, externalRoot);
        NativeCore.addIoRule("/sdcard/Android/data/" + packageName, externalRoot);

        // The host's own directories must never be rewritten, or the engine would isolate itself.
        NativeCore.addIoWhitelist(hostContext.getFilesDir().getAbsolutePath());
        NativeCore.addIoWhitelist(hostContext.getCacheDir().getAbsolutePath());
        NativeCore.addIoWhitelist(hostContext.getPackageCodePath());
        NativeCore.addIoWhitelist(dataRoot + "/proc");

        NativeCore.setProcRedirects(maps.getAbsolutePath(), cmdline.getAbsolutePath());

        int ioHooks = NativeCore.installIoHooks();
        if (ioHooks == 0) {
            Log.w(TAG, "storage isolation unavailable: libc hooks could not be installed");
        }
        NativeCore.installNativeLoadHook(libDir.getAbsolutePath());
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
    private static void ensureNativeLibraries(String apkPath, File libDir) {
        String[] existing = libDir.list();
        if (existing != null && existing.length > 0) {
            return;
        }
        try (ZipFile zip = new ZipFile(apkPath)) {
            // Prefer the device's own ABI order, mirroring how the platform loader picks a library.
            for (String abi : Build.SUPPORTED_ABIS) {
                if (extractAbi(zip, abi, libDir) > 0) {
                    Log.i(TAG, "extracted native libraries for " + abi);
                    return;
                }
            }
        } catch (Throwable error) {
            // A pure-Java app needs nothing here; one that does reports the missing library itself.
            Log.w(TAG, "could not extract native libraries from " + apkPath, error);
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

    private static Resources buildResources(Context hostContext, String apkPath) throws Exception {
        AssetManager assets = AssetManager.class.getDeclaredConstructor().newInstance();
        Method addAssetPath = AssetManager.class.getDeclaredMethod("addAssetPath", String.class);
        addAssetPath.setAccessible(true);
        Object added = addAssetPath.invoke(assets, apkPath);
        if (added instanceof Integer && (Integer) added == 0) {
            throw new IllegalStateException("AssetManager rejected " + apkPath);
        }
        Resources hostResources = hostContext.getResources();
        return new Resources(assets, hostResources.getDisplayMetrics(),
                hostResources.getConfiguration());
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

            Method attachBaseContext = android.content.ContextWrapper.class
                    .getDeclaredMethod("attachBaseContext", Context.class);
            attachBaseContext.setAccessible(true);
            attachBaseContext.invoke(application, guestContext);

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
    public ClassLoader classLoader() {
        return classLoader;
    }

    @Override
    public Resources resources() {
        return resources;
    }

    @Override
    public ActivityInfo activityInfoFor(String className) {
        return className != null ? activities.get(className) : null;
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
        return component != null && proxyActivityClassName.equals(component.getClassName());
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
