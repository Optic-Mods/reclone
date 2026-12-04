package io.reclone.engine.hook;

import android.os.Build;
import io.reclone.engine.diagnostics.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import io.reclone.engine.api.HookStatus;

/**
 * Installs the hook set for a guest process.
 *
 * Hooks are independent: each one is attempted, and a failure is recorded and skipped instead of
 * aborting the rest. That is what allows the engine to run on an Android release where one
 * framework detail changed, with a reduced but working virtualization surface, and to say exactly
 * which capability is missing.
 */
public final class HookManager {

    private static final String TAG = "ReCloneHook";

    private static final HookManager INSTANCE = new HookManager();

    private final List<IHook> mHooks = new CopyOnWriteArrayList<>();
    private final Map<String, Boolean> mResults = new ConcurrentHashMap<>();

    private volatile boolean mInitialised;

    private HookManager() {
    }

    public static HookManager get() {
        return INSTANCE;
    }

    /** Registers a hook; duplicates are ignored so re-bootstrapping a process is safe. */
    public void add(IHook hook) {
        if (hook == null || hook.name() == null) {
            return;
        }
        for (IHook existing : mHooks) {
            if (existing.name().equals(hook.name())) {
                return;
            }
        }
        mHooks.add(hook);
    }

    /** Installs every registered hook that supports {@code apiLevel}. */
    public synchronized void installAll(int apiLevel) {
        for (IHook hook : mHooks) {
            if (apiLevel < hook.minimumApiLevel()) {
                mResults.put(hook.name(), false);
                Log.i(TAG, hook.name() + ": skipped on API " + apiLevel);
                continue;
            }
            boolean installed;
            try {
                installed = hook.install();
            } catch (Throwable error) {
                Log.w(TAG, hook.name() + ": install threw", error);
                installed = false;
            }
            mResults.put(hook.name(), installed);
        }
        mInitialised = true;
    }

    /** Reverses every installed hook; used when a guest process tears its runtime down. */
    public synchronized void uninstallAll() {
        for (IHook hook : mHooks) {
            try {
                hook.uninstall();
            } catch (Throwable error) {
                Log.w(TAG, hook.name() + ": uninstall threw", error);
            }
            mResults.remove(hook.name());
        }
        mInitialised = false;
    }

    public boolean isInitialised() {
        return mInitialised;
    }

    public boolean isInstalled(String name) {
        return Boolean.TRUE.equals(mResults.get(name));
    }

    public int installedCount() {
        int count = 0;
        for (Boolean value : mResults.values()) {
            if (Boolean.TRUE.equals(value)) {
                count++;
            }
        }
        return count;
    }

    public int failedCount() {
        int count = 0;
        for (Boolean value : mResults.values()) {
            if (!Boolean.TRUE.equals(value)) {
                count++;
            }
        }
        return count;
    }

    /** Structured per-hook status for {@code EngineInfo}. */
    public static List<HookStatus> status() {
        List<HookStatus> statuses = new ArrayList<>();
        for (IHook hook : INSTANCE.mHooks) {
            Boolean installed = INSTANCE.mResults.get(hook.name());
            String detail = installed == null
                    ? "pending"
                    : (installed ? "" : "unavailable on API " + Build.VERSION.SDK_INT);
            statuses.add(new HookStatus(hook.name(), Boolean.TRUE.equals(installed), detail));
        }
        Collections.sort(statuses, new Comparator<HookStatus>() {
            @Override
            public int compare(HookStatus left, HookStatus right) {
                return left.getName().compareTo(right.getName());
            }
        });
        return statuses;
    }

    /** Human-readable per-hook status for the engine-status screen and logs. */
    public List<String> statusLines() {
        List<String> lines = new ArrayList<>();
        for (IHook hook : mHooks) {
            Boolean installed = mResults.get(hook.name());
            String state = installed == null ? "pending" : (installed ? "active" : "unavailable");
            lines.add(hook.name() + ": " + state);
        }
        Collections.sort(lines);
        return lines;
    }
}
