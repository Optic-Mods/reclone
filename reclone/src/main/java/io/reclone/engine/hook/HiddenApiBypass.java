package io.reclone.engine.hook;

import android.os.Build;

import io.reclone.engine.diagnostics.Log;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Hidden-API exemption that needs neither an exported ART symbol nor a JNI method lookup.
 *
 * <p>Why this exists: on API 30+ both other paths are dead ends. {@code libart.so} is shipped
 * stripped inside the ART APEX, so {@code VMRuntime_setHiddenApiExemptions} is not exported and the
 * ELF lookup returns null. {@code JNIEnv::GetMethodID} is itself subject to hidden-API policy from
 * API 30, so it returns null for {@code setHiddenApiExemptions} and the JNI path fails before it can
 * even try. That is the "all exemption paths failed on API 34" state, which leaves every later
 * hidden lookup refused ({@code ActivityThread.mH}, {@code Activity.mApplication}, ...).
 *
 * <p>This lifts the restriction from the Java side instead. ART filters hidden members when a
 * lookup goes through reflection ({@code getDeclaredMethod}) or JNI ({@code GetMethodID}), but the
 * {@code Method} objects themselves stay reachable: every {@code ArtMethod} is in the class's raw
 * {@code methods} array. Reading that array with {@code sun.misc.Unsafe}, installing one entry into
 * a crafted {@code MethodHandle}, and letting {@code revealDirect} resolve it yields an exempt
 * {@code Method} for {@code setHiddenApiExemptions}. Invoking it then applies the process-wide
 * exemption, after which ordinary reflection into the framework works again.
 *
 * <p>The field offsets are not hardcoded. They are derived at runtime from mirror classes that
 * repeat the platform field declarations in the same order, so ART's own layout decides them. The
 * mirrors must therefore keep their exact field order and types, and R8 must not strip or reorder
 * them — see {@code app/proguard-rules.pro} and {@code reclone/proguard-rules.pro}.
 *
 * <p>Technique taken from LSPosed's {@code HiddenApiBypass}
 * (github.com/LSPosed/AndroidHiddenApiBypass, Apache-2.0), reimplemented here without the compile
 * time {@code sun.misc.Unsafe} / {@code VMRuntime} stubs so nothing shadows a platform class.
 *
 * <p>Every entry point catches {@link Throwable} and reports failure instead of propagating: if the
 * mirrors ever stop matching ART, the caller must simply fall back, never crash the guest.
 */
public final class HiddenApiBypass {

    private static final String TAG = "ReCloneHiddenApi";

    /** Signature prefix that exempts everything ("L" matches every type descriptor). */
    public static final String WILDCARD = "L";

    private static volatile boolean sInitialised;
    private static volatile boolean sReady;
    private static volatile String sFailure;

    private static Object sUnsafe;
    private static Method sObjectFieldOffset;
    private static Method sGetLong;
    private static Method sGetInt;
    /**
     * {@code Unsafe.getInt(long)} — reads at an absolute address. Distinct from
     * {@link #sGetInt}, which takes an object plus a field offset: the ArtMethod array pointer is
     * a raw address, so the object-taking form cannot be used on it.
     */
    private static Method sGetIntAtAddress;
    private static Method sGetObject;
    private static Method sPutLong;
    private static Method sPutObject;

    private static long sArtOffset;
    private static long sInfoOffset;
    private static long sMethodsOffset;
    private static long sMemberOffset;
    private static long sSize;
    private static long sBias;

    private HiddenApiBypass() {
    }

    /**
     * True when the mirror layout matched ART and the offsets could be derived.
     *
     * <p>Does not prove the exemption was applied; use {@link #exempt(String...)} for that.
     */
    public static boolean isAvailable() {
        ensureInitialised();
        return sReady;
    }

    /** The reason initialisation failed, or null when it succeeded. Diagnostics only. */
    public static String failureReason() {
        return sFailure;
    }

    /**
     * Applies the given exemption prefixes, then verifies them by reading ART's own list back.
     *
     * @return true only when ART reports the wildcard exemption as active.
     */
    public static boolean exempt(String... signaturePrefixes) {
        if (signaturePrefixes == null || signaturePrefixes.length == 0) {
            return false;
        }
        if (!isAvailable()) {
            return false;
        }
        try {
            Class<?> runtimeClass = Class.forName("dalvik.system.VMRuntime");
            List<Executable> methods = getDeclaredMethods(runtimeClass);
            Method getRuntime = findMethod(methods, "getRuntime", 0);
            Method setExemptions = findMethod(methods, "setHiddenApiExemptions", 1);
            if (getRuntime == null || setExemptions == null) {
                // Say what the walk DID see. Without the names, this line cannot distinguish "the
                // offsets are wrong" from "this ART renamed the entry points", and those need
                // opposite fixes.
                Log.w(TAG, "bypass: VMRuntime entry points not present (walked "
                        + methods.size() + " methods: " + names(methods) + ")");
                return false;
            }
            getRuntime.setAccessible(true);
            setExemptions.setAccessible(true);
            Object runtime = getRuntime.invoke(null);
            if (runtime == null) {
                Log.w(TAG, "bypass: VMRuntime.getRuntime() returned null");
                return false;
            }
            // The parameter is String[], so the whole array goes in as one argument.
            setExemptions.invoke(runtime, (Object) signaturePrefixes);
            boolean applied = isExempted(runtimeClass, WILDCARD);
            if (!applied) {
                Log.w(TAG, "bypass: exemption call returned but ART does not list it");
            }
            return applied;
        } catch (Throwable throwable) {
            Log.w(TAG, "bypass: exemption failed: " + throwable);
            return false;
        }
    }

    /**
     * All methods declared by {@code type}, including hidden ones reflection would refuse.
     *
     * <p>ArtMethod entries past the end of the array are skipped defensively, so a mirror that
     * drifted after a platform update yields a short list rather than an exception.
     */
    public static List<Executable> getDeclaredMethods(Class<?> type) {
        if (type == null || !ensureInitialised() || !sReady) {
            return new ArrayList<>();
        }
        return walkDeclaredMethods(type);
    }

    /**
     * The array walk itself, without the initialisation guard.
     *
     * <p>Split out so {@link #verifyOffsets()} can run it during initialisation, before
     * {@code sReady} is set: calling {@link #getDeclaredMethods} from there would recurse into this
     * class's own initialisation and never finish.
     */
    private static List<Executable> walkDeclaredMethods(Class<?> type) {
        List<Executable> result = new ArrayList<>();
        if (type.isPrimitive() || type.isArray() || type.isInterface()) {
            return result;
        }
        try {
            MethodHandle probe = MethodHandles.lookup()
                    .unreflect(Mirrors.NeverCall.class.getDeclaredMethod("a"));
            long methods = getLong(type, sMethodsOffset);
            if (methods == 0L) {
                Log.w(TAG, "bypass: no methods array for " + type.getName());
                return result;
            }
            int count = getIntAt(methods);
            // A plausible ArtMethod array holds a handful to a few thousand entries. A wildly
            // different number means the offsets no longer match this ART build.
            if (count <= 0 || count > 0x10000) {
                Log.w(TAG, "bypass: implausible method count " + count + " for " + type.getName());
                return result;
            }
            for (int i = 0; i < count; i++) {
                long artMethod = methods + (long) i * sSize + sBias;
                putLong(probe, sArtOffset, artMethod);
                putObject(probe, sInfoOffset, null);
                try {
                    MethodHandles.lookup().revealDirect(probe);
                } catch (Throwable ignored) {
                    // Not every slot is a method handle materialises; skip it.
                }
                Object info = getObject(probe, sInfoOffset);
                if (info == null) {
                    continue;
                }
                Object member = getObject(info, sMemberOffset);
                if (member instanceof Executable) {
                    result.add((Executable) member);
                }
            }
        } catch (Throwable throwable) {
            Log.w(TAG, "bypass: method walk failed for " + type.getName() + ": " + throwable);
        }
        return result;
    }

    private static boolean isExempted(Class<?> runtimeClass, String expected) {
        try {
            List<Executable> methods = getDeclaredMethods(runtimeClass);
            Method getExemptions = findMethod(methods, "getHiddenApiExemptions", 0);
            Method getRuntime = findMethod(methods, "getRuntime", 0);
            if (getExemptions == null || getRuntime == null) {
                return false;
            }
            getExemptions.setAccessible(true);
            getRuntime.setAccessible(true);
            Object runtime = getRuntime.invoke(null);
            Object value = getExemptions.invoke(runtime);
            if (!(value instanceof Object[])) {
                return false;
            }
            for (Object entry : (Object[]) value) {
                if (expected.equals(entry)) {
                    return true;
                }
            }
            return false;
        } catch (Throwable throwable) {
            return false;
        }
    }

    private static Method findMethod(List<Executable> methods, String name, int parameterCount) {
        for (Executable executable : methods) {
            if (executable instanceof Method
                    && executable.getName().equals(name)
                    && executable.getParameterTypes().length == parameterCount) {
                return (Method) executable;
            }
        }
        return null;
    }

    /**
     * Proves the derived offsets before anything is written through them.
     *
     * <p>{@code Mirrors.NeverCall} declares {@code a} and {@code b}, so a walk over its own method
     * array must surface both. If it does not — a shifted list, a partial one, or nothing — the
     * offsets do not describe this ART build, and going on would mean writing a bogus
     * {@code ArtMethod} pointer into a live {@code MethodHandle}. That is not a recoverable Java
     * exception: {@code revealDirect} dereferences the pointer, so a wrong offset takes the guest
     * down as a native crash with no stack trace. Refusing here turns that into a readable line.
     */
    private static void verifyOffsets() {
        List<Executable> probeMethods = walkDeclaredMethods(Mirrors.NeverCall.class);
        if (!containsName(probeMethods, "a") || !containsName(probeMethods, "b")) {
            throw new IllegalStateException("offset self-test failed on API "
                    + Build.VERSION.SDK_INT + ": NeverCall walked as [" + names(probeMethods)
                    + "] (size=" + sSize + " bias=" + sBias + " methods=" + sMethodsOffset + ")");
        }
    }

    private static boolean containsName(List<Executable> methods, String name) {
        for (Executable executable : methods) {
            if (executable.getName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    /** Comma-joined member names, bounded so a long list cannot flood the log. */
    private static String names(List<Executable> methods) {
        StringBuilder out = new StringBuilder();
        int limit = Math.min(methods.size(), 24);
        for (int i = 0; i < limit; i++) {
            if (out.length() > 0) {
                out.append(", ");
            }
            out.append(methods.get(i).getName());
        }
        if (methods.size() > limit) {
            out.append(", ... (").append(methods.size() - limit).append(" more)");
        }
        return out.length() == 0 ? "none" : out.toString();
    }

    private static boolean ensureInitialised() {
        if (sInitialised) {
            return sReady;
        }
        synchronized (HiddenApiBypass.class) {
            if (sInitialised) {
                return sReady;
            }
            try {
                deriveOffsets();
                verifyOffsets();
                sReady = true;
                Log.i(TAG, "bypass: ready on API " + Build.VERSION.SDK_INT
                        + " (size=" + sSize + " bias=" + sBias
                        + " methods=" + sMethodsOffset + " art=" + sArtOffset
                        + " info=" + sInfoOffset + " member=" + sMemberOffset + ")");
            } catch (Throwable throwable) {
                sFailure = String.valueOf(throwable);
                sReady = false;
                Log.w(TAG, "bypass: unavailable: " + sFailure);
            } finally {
                sInitialised = true;
            }
            return sReady;
        }
    }

    /**
     * Derives the ART offsets from the mirrors.
     *
     * <p>{@code size} and {@code bias} come from two known-empty methods: the distance between
     * their {@code ArtMethod} pointers is the stride of the array, and comparing that with the
     * class's own {@code methods} pointer yields the offset between an array slot and the pointer
     * ART stores there.
     */
    private static void deriveOffsets() throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Method getUnsafe = unsafeClass.getDeclaredMethod("getUnsafe");
        getUnsafe.setAccessible(true);
        sUnsafe = getUnsafe.invoke(null);
        if (sUnsafe == null) {
            throw new IllegalStateException("sun.misc.Unsafe.getUnsafe() returned null");
        }

        sObjectFieldOffset = unsafeClass.getMethod("objectFieldOffset", Field.class);
        sGetLong = unsafeClass.getMethod("getLong", Object.class, long.class);
        sGetInt = unsafeClass.getMethod("getInt", Object.class, long.class);
        try {
            sGetIntAtAddress = unsafeClass.getMethod("getInt", long.class);
        } catch (NoSuchMethodException absent) {
            // Older libcore only ships the object-taking form, which treats a null target as an
            // absolute address. Keep the whole bypass usable instead of failing to initialise.
            sGetIntAtAddress = null;
        }
        sGetObject = unsafeClass.getMethod("getObject", Object.class, long.class);
        sPutLong = unsafeClass.getMethod("putLong", Object.class, long.class, long.class);
        sPutObject = unsafeClass.getMethod("putObject", Object.class, long.class, Object.class);

        sArtOffset = objectFieldOffset(Mirrors.MethodHandle.class.getDeclaredField("artFieldOrMethod"));
        sInfoOffset = objectFieldOffset(Mirrors.MethodHandleImpl.class.getDeclaredField("info"));
        sMethodsOffset = objectFieldOffset(Mirrors.Class.class.getDeclaredField("methods"));
        sMemberOffset = objectFieldOffset(Mirrors.HandleInfo.class.getDeclaredField("member"));

        MethodHandle handleA = MethodHandles.lookup()
                .unreflect(Mirrors.NeverCall.class.getDeclaredMethod("a"));
        MethodHandle handleB = MethodHandles.lookup()
                .unreflect(Mirrors.NeverCall.class.getDeclaredMethod("b"));
        long addressA = getLong(handleA, sArtOffset);
        long addressB = getLong(handleB, sArtOffset);
        if (addressA == 0L || addressB == 0L) {
            throw new IllegalStateException("could not read ArtMethod pointers from method handles");
        }
        long classMethods = getLong(Mirrors.NeverCall.class, sMethodsOffset);
        sSize = addressB - addressA;
        sBias = addressA - classMethods - sSize;
        // Two adjacent ArtMethods are a few pointers apart; anything else means the mirrors drifted.
        if (sSize <= 0L || sSize > 512L || sBias > 512L || sBias < -512L) {
            throw new IllegalStateException(
                    "implausible ArtMethod stride " + sSize + " / bias " + sBias);
        }
    }

    private static long objectFieldOffset(Field field) throws Exception {
        return (Long) sObjectFieldOffset.invoke(sUnsafe, field);
    }

    private static long getLong(Object target, long offset) throws Exception {
        return (Long) sGetLong.invoke(sUnsafe, target, offset);
    }

    private static int getInt(Object target, long offset) throws Exception {
        return (Integer) sGetInt.invoke(sUnsafe, target, offset);
    }

    private static int getIntAt(long address) throws Exception {
        if (sGetIntAtAddress != null) {
            return (Integer) sGetIntAtAddress.invoke(sUnsafe, address);
        }
        return getInt(null, address);
    }

    private static Object getObject(Object target, long offset) throws Exception {
        return sGetObject.invoke(sUnsafe, target, offset);
    }

    private static void putLong(Object target, long offset, long value) throws Exception {
        sPutLong.invoke(sUnsafe, target, offset, value);
    }

    private static void putObject(Object target, long offset, Object value) throws Exception {
        sPutObject.invoke(sUnsafe, target, offset, value);
    }

    /**
     * Field-order mirrors of the platform classes whose layout the offsets are read from.
     *
     * <p>These are never used at runtime as their own type: the offsets derived from them are
     * applied to the real {@code java.lang.Class}, {@code MethodHandle} and
     * {@code MethodHandleInfo} instances. They only have to declare the same fields, in the same
     * order, so ART assigns the same offsets. Field names are irrelevant to layout; they are kept
     * for readability.
     */
    static final class Mirrors {

        private Mirrors() {
        }

        /** Mirrors {@code java.lang.invoke.MethodHandle}. */
        static class MethodHandle {
            private final java.lang.invoke.MethodType type = null;
            private java.lang.invoke.MethodType nominalType;
            private java.lang.invoke.MethodHandle cachedSpreadInvoker;
            protected final int handleKind = 0;
            protected final long artFieldOrMethod = 0;
        }

        /** Mirrors {@code java.lang.invoke.MethodHandleImpl}. */
        static final class MethodHandleImpl extends MethodHandle {
            private final Object info = null;
        }

        /** Mirrors {@code java.lang.invoke.MethodHandleInfo} (the concrete class ART returns). */
        static final class HandleInfo {
            private final java.lang.reflect.Member member = null;
            private final Object handle = null;
        }

        /** Mirrors {@code java.lang.Class} in its libcore declaration order. */
        static final class Class {
            private transient ClassLoader classLoader;
            // Fully qualified: bare `Class` inside this type is this mirror, not java.lang.Class,
            // and a nested class cannot be given type parameters.
            private transient java.lang.Class<?> componentType;
            private transient Object dexCache;
            private transient Object extData;
            private transient Object[] ifTable;
            private transient String name;
            private transient java.lang.Class<?> superClass;
            private transient Object vtable;
            private transient long iFields;
            private transient long methods;
            private transient long sFields;
            private transient int accessFlags;
            private transient int classFlags;
            private transient int classSize;
            private transient int clinitThreadId;
            private transient int dexClassDefIndex;
            private transient volatile int dexTypeIndex;
            private transient int numReferenceInstanceFields;
            private transient int numReferenceStaticFields;
            private transient int objectSize;
            private transient int objectSizeAllocFastPath;
            private transient int primitiveType;
            private transient int referenceInstanceOffsets;
            private transient int status;
            private transient short copiedMethodsOffset;
            private transient short virtualMethodsOffset;
        }

        /** Two empty methods whose ArtMethod pointers give the array stride. */
        static class NeverCall {
            static void a() {
            }

            static void b() {
            }
        }
    }
}
