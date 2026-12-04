package io.reclone.engine.hook;

import java.lang.reflect.Method;

/**
 * One intercepted method of a hooked object.
 *
 * The three-phase shape mirrors BCore's `MethodHook`: [beforeHook] can short-circuit a call,
 * [hook] replaces it, and [afterHook] can rewrite the result. [isEnable] lets a hook turn itself
 * off on API levels where its assumptions do not hold, without uninstalling the whole stub.
 */
public abstract class MethodHook {

    private final String methodName;

    protected MethodHook(String methodName) {
        this.methodName = methodName;
    }

    public String getMethodName() {
        return methodName;
    }

    /** Return non-null to answer the call immediately. */
    public Object beforeHook(Object who, Method method, Object[] args) throws Throwable {
        return null;
    }

    /** Replacement implementation. */
    public abstract Object hook(Object who, Method method, Object[] args) throws Throwable;

    /** Rewrites a successful result. */
    public Object afterHook(Object result) {
        return result;
    }

    /** Hooks are enabled by default; override to degrade on unsupported API levels. */
    public boolean isEnable() {
        return true;
    }
}
