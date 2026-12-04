package io.reclone.engine.hook;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Reflection variant that never throws.
 *
 * Used by hooks that must survive an API-level difference: a missing field on Android 15 must
 * disable that one hook, not crash the guest process. The first failure is retained so the
 * engine can report why a hook is unavailable instead of silently doing nothing.
 */
public final class QuietReflector {

    private static volatile String lastFailure;

    private QuietReflector() {
    }

    public static Class<?> findClass(String name) {
        try {
            return Reflector.findClass(name);
        } catch (Throwable error) {
            record(error);
            return null;
        }
    }

    public static Field findField(Class<?> type, String name) {
        if (type == null) {
            return null;
        }
        try {
            return Reflector.findField(type, name);
        } catch (Throwable error) {
            record(error);
            return null;
        }
    }

    public static Method findMethod(Class<?> type, String name, Class<?>... parameters) {
        if (type == null) {
            return null;
        }
        try {
            return Reflector.findMethod(type, name, parameters);
        } catch (Throwable error) {
            record(error);
            return null;
        }
    }

    public static Method findMethodByCount(Class<?> type, String name, int count) {
        if (type == null) {
            return null;
        }
        try {
            return Reflector.findMethodByCount(type, name, count);
        } catch (Throwable error) {
            record(error);
            return null;
        }
    }

    public static Object getField(Object target, String name) {
        try {
            return Reflector.getField(target, name);
        } catch (Throwable error) {
            record(error);
            return null;
        }
    }

    public static Object getStaticField(Class<?> type, String name) {
        try {
            return Reflector.getStaticField(type, name);
        } catch (Throwable error) {
            record(error);
            return null;
        }
    }

    public static boolean setField(Object target, String name, Object value) {
        try {
            Reflector.setField(target, name, value);
            return true;
        } catch (Throwable error) {
            record(error);
            return false;
        }
    }

    public static boolean setStaticField(Class<?> type, String name, Object value) {
        try {
            Reflector.setStaticField(type, name, value);
            return true;
        } catch (Throwable error) {
            record(error);
            return false;
        }
    }

    public static Object call(Object target, String name, Object... args) {
        try {
            return Reflector.call(target, name, args);
        } catch (Throwable error) {
            record(error);
            return null;
        }
    }

    public static Object callStatic(Class<?> type, String name, Object... args) {
        try {
            return Reflector.callStatic(type, name, args);
        } catch (Throwable error) {
            record(error);
            return null;
        }
    }

    public static Object newInstance(Class<?> type, Object... args) {
        try {
            return Reflector.newInstance(type, args);
        } catch (Throwable error) {
            record(error);
            return null;
        }
    }

    /** Last failure message, or null when every quiet lookup succeeded. */
    public static String lastFailure() {
        return lastFailure;
    }

    public static void clearFailure() {
        lastFailure = null;
    }

    private static void record(Throwable error) {
        lastFailure = error.getClass().getSimpleName() + ": " + error.getMessage();
    }
}
