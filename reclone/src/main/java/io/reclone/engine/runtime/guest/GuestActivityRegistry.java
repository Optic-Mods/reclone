package io.reclone.engine.runtime.guest;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Links a host proxy activity class back to the guest activity class it is currently standing in
 * for.
 *
 * <p>A guest activity is launched through {@code io.reclone.virtual.components.GuestProxyActivityN},
 * so when the guest calls {@code getPackageManager().getActivityInfo(getComponentName(), ...)} it
 * asks about the <em>proxy</em>, not about its own declared activity. The platform would answer
 * with the host's proxy info, which carries no {@code <meta-data>} — and
 * {@code android.app.NativeActivity} reads exactly that to learn the name of the native library it
 * must load. Without this mapping such a guest asks for {@code libmain.so} and dies with
 * "Unable to find native library main".
 *
 * <p>Each proxy component serves one activity at a time, so a proxy-to-guest map is unambiguous.
 */
public final class GuestActivityRegistry {

    private static final Map<String, String> GUEST_BY_PROXY = new ConcurrentHashMap<>();

    private GuestActivityRegistry() {
    }

    /** Records that {@code proxyClassName} is currently hosting {@code guestClassName}. */
    public static void register(String proxyClassName, String guestClassName) {
        if (proxyClassName == null || guestClassName == null) {
            return;
        }
        GUEST_BY_PROXY.put(proxyClassName, guestClassName);
    }

    /** Drops the mapping; the proxy can be reused for a different guest activity afterwards. */
    public static void unregister(String proxyClassName) {
        if (proxyClassName != null) {
            GUEST_BY_PROXY.remove(proxyClassName);
        }
    }

    /** The guest class hosted by {@code proxyClassName}, or {@code null} when it is not a proxy. */
    public static String guestClassFor(String proxyClassName) {
        return proxyClassName != null ? GUEST_BY_PROXY.get(proxyClassName) : null;
    }

    /** Test seam: clears every mapping. */
    public static void clear() {
        GUEST_BY_PROXY.clear();
    }
}
