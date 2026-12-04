package io.reclone.engine.hook;

import android.util.Log;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Base class for hooks that wrap a live framework object in a dynamic proxy.
 *
 * Dispatch is by method name, which keeps the mapping declarative: a stub lists its interceptors
 * as inner classes annotated with {@link Hooks.ProxyMethod} and does not need a switch statement
 * that drifts out of sync with the framework. Calls without an interceptor are forwarded to the
 * original object unchanged.
 */
public abstract class ClassInvocationStub implements InvocationHandler, IInjectHook {

    private static final String TAG = "ReCloneHook";

    private final Map<String, MethodHook> mHooks = new ConcurrentHashMap<>();
    private final String mName;

    private Object mBase;
    private Object mProxy;
    private volatile boolean mInstalled;

    protected ClassInvocationStub(String name) {
        mName = name;
    }

    /** The live object to wrap; {@code null} means the environment does not offer it. */
    @Override
    public abstract Object getWho();

    /** Writes {@code proxy} into the framework so future calls route through this handler. */
    @Override
    public abstract void inject(Object base, Object proxy);

    @Override
    public String name() {
        return mName;
    }

    @Override
    public boolean isInstalled() {
        return mInstalled;
    }

    /** The proxy created at install time, or {@code null} before installation. */
    protected final Object getProxyInvocation() {
        return mProxy;
    }

    /** The wrapped object, or {@code null} before installation. */
    protected final Object getBase() {
        return mBase;
    }

    @Override
    public boolean install() {
        if (mInstalled) {
            return true;
        }
        try {
            Object base = getWho();
            if (base == null) {
                Log.w(TAG, mName + ": nothing to hook in this environment");
                return false;
            }

            Class<?>[] interfaces = collectInterfaces(base.getClass());
            if (interfaces.length == 0) {
                Log.w(TAG, mName + ": " + base.getClass().getName() + " implements no interface");
                return false;
            }

            mBase = base;
            mProxy = Proxy.newProxyInstance(base.getClass().getClassLoader(), interfaces, this);

            bindAnnotatedHooks();
            inject(base, mProxy);

            mInstalled = true;
            Log.i(TAG, mName + ": installed with " + mHooks.size() + " interceptor(s)");
            return true;
        } catch (Throwable error) {
            Log.w(TAG, mName + ": install failed", error);
            mBase = null;
            mProxy = null;
            return false;
        }
    }

    /** Registers a hook programmatically (the annotation path calls this too). */
    protected final void addMethodHook(MethodHook hook) {
        if (hook != null && hook.getMethodName() != null) {
            mHooks.put(hook.getMethodName(), hook);
        }
    }

    /** Number of registered interceptors. */
    protected final int hookCount() {
        return mHooks.size();
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        MethodHook hook = mHooks.get(method.getName());
        if (hook == null || !hook.isEnable()) {
            return invokeBase(method, args);
        }

        Object shortCircuit = hook.beforeHook(mBase, method, args);
        if (shortCircuit != null) {
            return shortCircuit;
        }

        Object result = hook.hook(mBase, method, args);
        return hook.afterHook(result);
    }

    private Object invokeBase(Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(mBase, args);
        } catch (InvocationTargetException wrapped) {
            throw wrapped.getTargetException();
        }
    }

    /**
     * Instantiates the annotated inner hooks.
     *
     * A hook that cannot be constructed is logged and skipped: one broken interceptor must not
     * disable the rest of the stub.
     */
    private void bindAnnotatedHooks() {
        List<Class<?>> owners = new ArrayList<>();
        owners.add(getClass());
        Hooks.ScanClass scan = getClass().getAnnotation(Hooks.ScanClass.class);
        if (scan != null) {
            Collections.addAll(owners, scan.value());
        }

        for (Class<?> owner : owners) {
            for (Class<?> inner : owner.getDeclaredClasses()) {
                if (!MethodHook.class.isAssignableFrom(inner)) {
                    continue;
                }
                Hooks.ProxyMethod single = inner.getAnnotation(Hooks.ProxyMethod.class);
                Hooks.ProxyMethods multiple = inner.getAnnotation(Hooks.ProxyMethods.class);
                if (single == null && multiple == null) {
                    continue;
                }
                try {
                    java.lang.reflect.Constructor<?> constructor = inner.getDeclaredConstructor();
                    constructor.setAccessible(true);
                    MethodHook hook = (MethodHook) constructor.newInstance();
                    if (single != null) {
                        addMethodHook(new RenamedHook(single.value(), hook));
                    }
                    if (multiple != null) {
                        for (String methodName : multiple.value()) {
                            addMethodHook(new RenamedHook(methodName, hook));
                        }
                    }
                } catch (Throwable error) {
                    Log.w(TAG, mName + ": cannot instantiate " + inner.getName(), error);
                }
            }
        }
    }

    private static Class<?>[] collectInterfaces(Class<?> type) {
        Set<Class<?>> found = new LinkedHashSet<>();
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            Collections.addAll(found, current.getInterfaces());
        }
        return found.toArray(new Class<?>[0]);
    }

    /** Adapter that binds an existing hook instance to a different method name. */
    private static final class RenamedHook extends MethodHook {

        private final MethodHook mDelegate;

        RenamedHook(String methodName, MethodHook delegate) {
            super(methodName);
            mDelegate = delegate;
        }

        @Override
        public Object beforeHook(Object who, Method method, Object[] args) throws Throwable {
            return mDelegate.beforeHook(who, method, args);
        }

        @Override
        public Object hook(Object who, Method method, Object[] args) throws Throwable {
            return mDelegate.hook(who, method, args);
        }

        @Override
        public Object afterHook(Object result) {
            return mDelegate.afterHook(result);
        }

        @Override
        public boolean isEnable() {
            return mDelegate.isEnable();
        }
    }
}
