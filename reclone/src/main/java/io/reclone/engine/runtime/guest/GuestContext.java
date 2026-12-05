package io.reclone.engine.runtime.guest;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.content.res.AssetManager;
import android.content.res.Resources;

import java.io.File;

/**
 * Context handed to a guest {@code Application}.
 *
 * <p>The guest must never observe the host's identity: {@code getPackageName()},
 * {@code getFilesDir()}, {@code getDatabasePath()} and the resources all have to answer as the
 * virtual package. This wrapper does that without constructing a framework {@code ContextImpl},
 * which would depend on private constructors that change between releases.
 *
 * <p>Filesystem paths returned here are the guest-visible ones ({@code /data/user/0/<pkg>}); the
 * native IO layer maps them onto the real per-package directory, so code that hardcodes
 * {@code /data/data/<pkg>} is isolated as well.
 */
public final class GuestContext extends ContextWrapper {

    private final Resources resources;
    private final String packageName;
    private final ApplicationInfo applicationInfo;
    private final ClassLoader classLoader;
    private final File dataDir;
    private final File filesDir;
    private final File cacheDir;
    private final File externalDir;

    public GuestContext(Context base,
                        Resources resources,
                        String packageName,
                        ApplicationInfo applicationInfo,
                        ClassLoader classLoader,
                        File dataDir,
                        File externalDir) {
        super(base);
        this.resources = resources;
        this.packageName = packageName;
        this.applicationInfo = applicationInfo;
        this.classLoader = classLoader;
        this.dataDir = dataDir;
        this.filesDir = new File(dataDir, "files");
        this.cacheDir = new File(dataDir, "cache");
        this.externalDir = externalDir;
    }

    @Override
    public Resources getResources() {
        return resources;
    }

    @Override
    public AssetManager getAssets() {
        return resources.getAssets();
    }

    @Override
    public String getPackageName() {
        return packageName;
    }

    @Override
    public Context getApplicationContext() {
        return this;
    }

    @Override
    public ClassLoader getClassLoader() {
        return classLoader;
    }

    @Override
    public ApplicationInfo getApplicationInfo() {
        return applicationInfo;
    }

    @Override
    public String getPackageCodePath() {
        return applicationInfo.sourceDir;
    }

    @Override
    public File getFilesDir() {
        filesDir.mkdirs();
        return filesDir;
    }

    /** The package data dir (`blackbox/data/user/<uid>/<pkg>`), as `Context.getDataDir()` reports. */
    @Override
    public File getDataDir() {
        dataDir.mkdirs();
        return dataDir;
    }

    @Override
    public File getCacheDir() {
        cacheDir.mkdirs();
        return cacheDir;
    }

    @Override
    public File getDir(String name, int mode) {
        File directory = new File(dataDir, "app_" + name);
        directory.mkdirs();
        return directory;
    }

    @Override
    public File getDatabasePath(String name) {
        File directory = new File(dataDir, "databases");
        directory.mkdirs();
        return new File(directory, name);
    }

    @Override
    public File getExternalFilesDir(String type) {
        File base = new File(externalDir, "files");
        File target = type == null ? base : new File(base, type);
        target.mkdirs();
        return target;
    }

    @Override
    public File getExternalCacheDir() {
        File target = new File(externalDir, "cache");
        target.mkdirs();
        return target;
    }

    /** A guest package resolves package contexts to itself, never to the host. */
    @Override
    public Context createPackageContext(String targetPackage, int flags) {
        return this;
    }
}
