package io.reclone.engine.hook;

import android.os.Build;

import io.reclone.engine.nativebridge.NativeCore;

/**
 * Hidden-API exemption facade.
 *
 * <p>Two mechanisms exist and neither is reliable everywhere, so both are tried in an order that
 * depends on the platform:
 *
 * <ul>
 *   <li><b>Native</b> ({@code src/main/cpp/HiddenApi.cpp}) — calls
 *       {@code VMRuntime.setHiddenApiExemptions} through JNI, then through ART's exported symbol.
 *       Cheap and proven up to API 29. From API 30 both halves break: JNI method lookup is itself
 *       subject to hidden-API policy, and libart ships stripped inside the ART APEX so the symbol
 *       is not exported.</li>
 *   <li><b>Unsafe</b> ({@link HiddenApiBypass}) — reaches the same method through the class's raw
 *       {@code methods} array, which no lookup filter touches. Costs one reflective pass, and is
 *       the only path that works on API 30+.</li>
 * </ul>
 *
 * <p>Below API 30 the native path runs first because it cannot crash a guest; the Unsafe path is
 * the last resort. From API 30 the Unsafe path goes first, since the native attempt is known to
 * fail there and only produces two alarming error lines before doing so.
 *
 * <p>Callers must treat {@link Status#PARTIAL} and {@link Status#UNAVAILABLE} as "hidden reflection
 * may fail" and use the guarded lookups in {@link Reflector} rather than assuming a member exists.
 */
public final class HiddenApi {

    /** Result of an exemption attempt. */
    public enum Status {
        /** Exemption applied and verified. */
        OK,
        /** The call returned, but the exemption could not be confirmed. */
        PARTIAL,
        /** No exemption path worked; treat hidden reflection as unreliable. */
        UNAVAILABLE;

        public boolean isAtLeastPartial() {
            return this != UNAVAILABLE;
        }
    }

    /** First API level where both native paths are dead ends. */
    private static final int API_STRIPPED_ART = 30;

    private static final String TAG = "ReCloneHiddenApi";

    /** Whether the Unsafe path actually got as far as calling the exemption. */
    private static volatile boolean sUnsafeAttempted;

    private static volatile Status sStatus;

    private HiddenApi() {
    }

    /**
     * Applies the exemption once per process and caches the result.
     *
     * <p>Must be called before the first hidden member lookup in a guest process.
     */
    public static Status prepare() {
        Status cached = sStatus;
        if (cached != null) {
            return cached;
        }
        synchronized (HiddenApi.class) {
            if (sStatus == null) {
                sStatus = attempt();
            }
            return sStatus;
        }
    }

    /**
     * Same as {@link #prepare()}, in the {@code NativeCore.HIDDEN_API_*} numbering.
     *
     * <p>Kept so the launch-path diagnostics can keep reporting a single numeric status while the
     * decision itself lives here.
     */
    public static int prepareCode() {
        switch (prepare()) {
            case OK:
                return NativeCore.HIDDEN_API_OK;
            case PARTIAL:
                return NativeCore.HIDDEN_API_PARTIAL;
            default:
                break;
        }
        // "Never tried" has to stay distinct from "ART refused" (see AGENTS.md): when the native
        // core is absent and the Unsafe path could not run either, reporting 2 would claim a
        // refusal that never happened and send the next reader after the wrong cause.
        if (!sUnsafeAttempted && NativeCore.hiddenApiStatus() == NativeCore.HIDDEN_API_SKIPPED) {
            return NativeCore.HIDDEN_API_SKIPPED;
        }
        return NativeCore.HIDDEN_API_UNAVAILABLE;
    }

    /** Last known status, without attempting anything. */
    public static Status status() {
        Status cached = sStatus;
        return cached != null ? cached : Status.UNAVAILABLE;
    }

    /** True when hidden reflection can be expected to work. */
    public static boolean isUsable() {
        return prepare() == Status.OK;
    }

    /** Resets the cached status; used by tests and when a guest process re-bootstraps. */
    public static void reset() {
        sUnsafeAttempted = false;
        sStatus = null;
    }

    private static Status attempt() {
        if (Build.VERSION.SDK_INT >= API_STRIPPED_ART) {
            Status unsafe = attemptUnsafe();
            if (unsafe == Status.OK) {
                io.reclone.engine.diagnostics.Log.i(TAG, "hidden-API exemption applied via Unsafe");
                return Status.OK;
            }
            Status nativeStatus = mapStatus(NativeCore.prepareHiddenApi());
            // Whichever succeeded wins; a PARTIAL from either is the honest answer otherwise.
            if (nativeStatus == Status.OK) {
                io.reclone.engine.diagnostics.Log.i(TAG, "hidden-API exemption applied via native");
                return Status.OK;
            }
            return unsafe == Status.PARTIAL || nativeStatus == Status.PARTIAL
                    ? Status.PARTIAL
                    : Status.UNAVAILABLE;
        }

        Status nativeStatus = mapStatus(NativeCore.prepareHiddenApi());
        if (nativeStatus == Status.OK) {
            io.reclone.engine.diagnostics.Log.i(TAG, "hidden-API exemption applied via native");
            return Status.OK;
        }
        Status unsafe = attemptUnsafe();
        if (unsafe == Status.OK) {
            io.reclone.engine.diagnostics.Log.i(TAG, "hidden-API exemption applied via Unsafe");
            return Status.OK;
        }
        return nativeStatus == Status.PARTIAL || unsafe == Status.PARTIAL
                ? Status.PARTIAL
                : Status.UNAVAILABLE;
    }

    private static Status attemptUnsafe() {
        try {
            if (!HiddenApiBypass.isAvailable()) {
                // Not an attempt: the mirrors did not match ART, so nothing was called. The reason
                // is the only thing that separates a wrong mirror from a renamed ART entry point,
                // and those need opposite fixes, so never swallow it.
                io.reclone.engine.diagnostics.Log.w(TAG,
                        "Unsafe path unavailable: " + HiddenApiBypass.failureReason());
                return Status.UNAVAILABLE;
            }
            sUnsafeAttempted = true;
            if (HiddenApiBypass.exempt(HiddenApiBypass.WILDCARD)) {
                return Status.OK;
            }
            return Status.UNAVAILABLE;
        } catch (Throwable throwable) {
            // The bypass is defensive already; this is the belt for a link-time surprise.
            io.reclone.engine.diagnostics.Log.w(TAG, "Unsafe path threw: " + throwable);
            return Status.UNAVAILABLE;
        }
    }

    private static Status mapStatus(int nativeStatus) {
        switch (nativeStatus) {
            case NativeCore.HIDDEN_API_OK:
                return Status.OK;
            case NativeCore.HIDDEN_API_PARTIAL:
                return Status.PARTIAL;
            default:
                return Status.UNAVAILABLE;
        }
    }
}
