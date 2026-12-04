package io.reclone.engine.hook;

import io.reclone.engine.nativebridge.NativeCore;

/**
 * Hidden-API exemption facade.
 *
 * <p>This deliberately does <em>not</em> call {@code VMRuntime.setHiddenApiExemptions} itself.
 * ART evaluates hidden-API policy against the caller's domain, and a Java caller is always in the
 * "application" domain, so the call is refused or silently ignored there. The exemption is
 * therefore applied from native code (see {@code src/main/cpp/HiddenApi.cpp}) and this class only
 * reports the outcome.
 *
 * <p>Callers must treat {@link Status#PARTIAL} and {@link Status#UNAVAILABLE} as "hidden
 * reflection may fail" and use the guarded lookups in {@link Reflector} rather than assuming a
 * member exists.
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
                sStatus = mapStatus(NativeCore.prepareHiddenApi());
            }
            return sStatus;
        }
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
        sStatus = null;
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
