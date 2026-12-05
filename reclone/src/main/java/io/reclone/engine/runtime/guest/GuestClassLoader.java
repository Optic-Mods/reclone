package io.reclone.engine.runtime.guest;

import dalvik.system.PathClassLoader;

/**
 * Class loader for a virtual app's dex files.
 *
 * <p>It is a {@link PathClassLoader} with one deliberate difference: classes are looked up in the
 * guest's own dex files <em>before</em> the host's class loader, instead of after it.
 *
 * <p>The parent of a guest loader has to be the host's loader, because the guest code is driven by
 * engine classes ({@code io.reclone.engine.runtime.guest.*}) and the process itself runs the host
 * app. A stock {@code PathClassLoader} resolves parent-first, so any guest class whose name also
 * exists in the host APK is answered by the host's copy. Release builds make that collision real
 * rather than theoretical: R8 renames engine internals to two-letter names such as {@code V1.a},
 * which is exactly the shape of an obfuscated app's own classes. The observed failure was a guest
 * {@code Application} dying with
 *
 * <pre>
 * NoSuchMethodError: No direct method &lt;init&gt;(Lcom/localapi/LocalApiApp;)V in class LV1/a;
 *   (declaration of 'V1.a' appears in /data/app/~~...==/io.reclone-.../base.apk)
 * </pre>
 *
 * <p>— the host's {@code V1.a} had been loaded instead of the app's. Guest-first lookup fixes the
 * whole family of that error: an obfuscated app can only ever see its own classes.
 *
 * <p>Framework and engine packages stay parent-first on purpose. {@code android.*} lives in the boot
 * class loader, and the engine's own types must be the very same {@code Class} objects on both
 * sides of the boundary — a second copy of {@code GuestEnvironment} would not implement the
 * interface the engine checks for.
 */
public final class GuestClassLoader extends PathClassLoader {

    /**
     * Packages answered by the host loader first: the platform, the language runtime, and the
     * engine's own API. Everything else is resolved from the virtual app's dex files first.
     */
    private static final String[] HOST_FIRST_PREFIXES = {
            "android.",
            "com.android.",
            "dalvik.",
            "java.",
            "javax.",
            "sun.",
            "libcore.",
            "org.json.",
            "org.w3c.",
            "org.xmlpull.",
            "io.reclone.",
    };

    /**
     * @param dexPath             the virtual APK first, then every split, colon-separated
     * @param librarySearchPath   the guest's extracted native libraries
     * @param parent              the host's class loader, used for everything in
     *                            {@link #HOST_FIRST_PREFIXES}
     */
    public GuestClassLoader(String dexPath, String librarySearchPath, ClassLoader parent) {
        super(dexPath, librarySearchPath, parent);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (name == null || isHostFirst(name)) {
            return super.loadClass(name, resolve);
        }
        Class<?> loaded = findLoadedClass(name);
        if (loaded == null) {
            try {
                loaded = findClass(name);
            } catch (ClassNotFoundException missingFromGuest) {
                // Not the app's class after all: let the host loader answer it. A guest that uses
                // an engine helper or a framework-adjacent library still resolves normally.
                loaded = null;
            }
        }
        if (loaded != null) {
            if (resolve) {
                resolveClass(loaded);
            }
            return loaded;
        }
        return super.loadClass(name, resolve);
    }

    private static boolean isHostFirst(String name) {
        for (String prefix : HOST_FIRST_PREFIXES) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
