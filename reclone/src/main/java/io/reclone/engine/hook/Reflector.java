package io.reclone.engine.hook;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cached reflection helper for framework internals.
 *
 * Everything the engine touches (`ActivityThread`, `LoadedApk`, `IPackageManager`, ...) is
 * non-SDK API, so it is resolved by name at runtime and never linked at compile time. Lookups
 * walk the superclass chain, are cached per (type, name), and failures surface as a
 * {@link ReflectiveOperationException} with the original cause preserved so a caller can decide
 * whether to degrade or fail.
 *
 * This is the same role BCore's `Reflector`/`ReflectionClass` pair plays: a small, predictable
 * surface over the platform's hidden members.
 */
public final class Reflector {

    private static final Map<String, Class<?>> CLASS_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Field> FIELD_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Method> METHOD_CACHE = new ConcurrentHashMap<>();

    private Reflector() {
    }

    public static Class<?> findClass(String name) throws ClassNotFoundException {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        return findClass(name, loader == null ? Reflector.class.getClassLoader() : loader);
    }

    public static Class<?> findClass(String name, ClassLoader loader) throws ClassNotFoundException {
        Class<?> cached = CLASS_CACHE.get(name);
        if (cached != null) {
            return cached;
        }
        Class<?> resolved = Class.forName(name, false, loader);
        CLASS_CACHE.put(name, resolved);
        return resolved;
    }

    public static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        String key = type.getName() + '#' + name;
        Field cached = FIELD_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Field field = current.getDeclaredField(name);
                field.setAccessible(true);
                FIELD_CACHE.put(key, field);
                return field;
            } catch (NoSuchFieldException ignored) {
                // Keep walking up; the member usually lives in a base class.
            }
        }
        throw new NoSuchFieldException(type.getName() + '.' + name);
    }

    public static Method findMethod(Class<?> type, String name, Class<?>... parameterTypes)
            throws NoSuchMethodException {
        StringBuilder keyBuilder = new StringBuilder(type.getName()).append('#').append(name);
        for (Class<?> parameterType : parameterTypes) {
            keyBuilder.append(':').append(parameterType.getName());
        }
        String key = keyBuilder.toString();
        Method cached = METHOD_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name, parameterTypes);
                method.setAccessible(true);
                METHOD_CACHE.put(key, method);
                return method;
            } catch (NoSuchMethodException ignored) {
                // Continue with the superclass.
            } catch (SecurityException denied) {
                // setAccessible refused: the member exists but stays inaccessible. Try the bypass.
                break;
            }
        }
        // Every direct lookup was refused or found nothing, which is what a failed hidden-API
        // exemption looks like: the member exists but the filter hides it from getDeclaredMethod.
        Method bypassed = findViaBypass(type, name, parameterTypes);
        if (bypassed != null) {
            METHOD_CACHE.put(key, bypassed);
            return bypassed;
        }
        throw new NoSuchMethodException(type.getName() + '.' + name);
    }

    /**
     * Finds a hidden method through the raw {@code ArtMethod} array.
     *
     * <p>{@link HiddenApiBypass#getDeclaredMethods} reads the class's method table directly, so it
     * sees members that {@code getDeclaredMethod} filters out when the hidden-API exemption did not
     * apply. This is the fallback that keeps hooks working on API 30+ devices where every
     * exemption path is refused.
     */
    private static Method findViaBypass(Class<?> type, String name, Class<?>[] parameterTypes) {
        if (!HiddenApiBypass.isAvailable()) {
            return null;
        }
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (Executable executable : HiddenApiBypass.getDeclaredMethods(current)) {
                if (!(executable instanceof Method)) {
                    continue;
                }
                Method method = (Method) executable;
                if (!method.getName().equals(name)
                        || !Arrays.equals(method.getParameterTypes(), parameterTypes)) {
                    continue;
                }
                try {
                    method.setAccessible(true);
                } catch (Throwable ignored) {
                    // Keep going: an inaccessible Method object is still better than none, and the
                    // caller decides whether it can be used.
                }
                return method;
            }
        }
        return null;
    }

    /**
     * Finds a method by name and argument count.
     *
     * Framework signatures change between API levels (an extra `Bundle` parameter appears, a
     * parameter type widens), so callers that only care about behaviour use this and get the
     * first compatible overload.
     */
    public static Method findMethodByCount(Class<?> type, String name, int parameterCount)
            throws NoSuchMethodException {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.getName().equals(name)
                        && method.getParameterTypes().length == parameterCount) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        // getDeclaredMethods itself only returns what the caller may see, so when it found nothing
        // the member is probably hidden rather than absent.
        if (HiddenApiBypass.isAvailable()) {
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                for (Executable executable : HiddenApiBypass.getDeclaredMethods(current)) {
                    if (executable instanceof Method
                            && executable.getName().equals(name)
                            && executable.getParameterTypes().length == parameterCount) {
                        return (Method) executable;
                    }
                }
            }
        }
        throw new NoSuchMethodException(type.getName() + '.' + name + '/' + parameterCount);
    }

    public static Object getField(Object target, String name) throws ReflectiveOperationException {
        if (target == null) {
            throw new NoSuchFieldException("target is null for field " + name);
        }
        return findField(target.getClass(), name).get(target);
    }

    public static Object getStaticField(Class<?> type, String name) throws ReflectiveOperationException {
        return findField(type, name).get(null);
    }

    public static void setField(Object target, String name, Object value)
            throws ReflectiveOperationException {
        if (target == null) {
            throw new NoSuchFieldException("target is null for field " + name);
        }
        findField(target.getClass(), name).set(target, value);
    }

    public static void setStaticField(Class<?> type, String name, Object value)
            throws ReflectiveOperationException {
        findField(type, name).set(null, value);
    }

    /** Invokes a method by name, matching the argument count. */
    public static Object call(Object target, String name, Object... args)
            throws ReflectiveOperationException {
        if (target == null) {
            throw new NoSuchMethodException("target is null for method " + name);
        }
        Method method = findMethodByCount(target.getClass(), name, args.length);
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (cause instanceof ReflectiveOperationException) {
                throw (ReflectiveOperationException) cause;
            }
            throw new ReflectiveOperationException(cause == null ? error : cause);
        }
    }

    public static Object callStatic(Class<?> type, String name, Object... args)
            throws ReflectiveOperationException {
        Method method = findMethodByCount(type, name, args.length);
        try {
            return method.invoke(null, args);
        } catch (InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (cause instanceof ReflectiveOperationException) {
                throw (ReflectiveOperationException) cause;
            }
            throw new ReflectiveOperationException(cause == null ? error : cause);
        }
    }

    public static Object newInstance(Class<?> type, Object... args)
            throws ReflectiveOperationException {
        for (Constructor<?> constructor : type.getDeclaredConstructors()) {
            if (constructor.getParameterTypes().length != args.length) {
                continue;
            }
            constructor.setAccessible(true);
            try {
                return constructor.newInstance(args);
            } catch (IllegalArgumentException ignored) {
                // Try the next constructor with the same arity.
            } catch (InvocationTargetException error) {
                Throwable cause = error.getCause();
                throw new ReflectiveOperationException(cause == null ? error : cause);
            }
        }
        throw new NoSuchMethodException(type.getName() + " constructor/" + args.length);
    }

    /** All interfaces implemented by [type] and its superclasses, used for dynamic proxies. */
    public static Class<?>[] allInterfaces(Class<?> type) {
        java.util.LinkedHashSet<Class<?>> interfaces = new java.util.LinkedHashSet<>();
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            collectInterfaces(current, interfaces);
        }
        return interfaces.toArray(new Class<?>[0]);
    }

    private static void collectInterfaces(Class<?> type, java.util.Set<Class<?>> sink) {
        for (Class<?> iface : type.getInterfaces()) {
            if (sink.add(iface)) {
                collectInterfaces(iface, sink);
            }
        }
    }

    /** True when [value] can be passed to a parameter of [parameterType]. */
    public static boolean isCompatible(Class<?> parameterType, Object value) {
        if (value == null) {
            return !parameterType.isPrimitive();
        }
        Class<?> boxed = box(parameterType);
        return boxed.isInstance(value);
    }

    private static Class<?> box(Class<?> type) {
        if (!type.isPrimitive()) {
            return type;
        }
        if (type == int.class) return Integer.class;
        if (type == long.class) return Long.class;
        if (type == boolean.class) return Boolean.class;
        if (type == byte.class) return Byte.class;
        if (type == char.class) return Character.class;
        if (type == short.class) return Short.class;
        if (type == float.class) return Float.class;
        if (type == double.class) return Double.class;
        return Void.class;
    }

    /** Convenience for diagnostics: is this member static? */
    public static boolean isStatic(Field field) {
        return Modifier.isStatic(field.getModifiers());
    }
}
