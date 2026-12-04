package io.reclone.engine.install;

import io.reclone.engine.api.VirtualAppInfo;

/**
 * Result of preparing an APK for the virtual environment.
 *
 * <p>Converted from Kotlin: the installer was moved to Java to rule out a stale-compilation
 * problem in CI, so this type moved with it rather than being left behind in the backup.
 */
public final class InstallOutcome {

    private final boolean success;
    private final VirtualAppInfo app;
    private final String message;

    public InstallOutcome(boolean success, VirtualAppInfo app, String message) {
        this.success = success;
        this.app = app;
        this.message = message == null ? "" : message;
    }

    public InstallOutcome(boolean success, String message) {
        this(success, null, message);
    }

    public boolean getSuccess() {
        return success;
    }

    /** The prepared app, or {@code null} when {@link #getSuccess()} is false. */
    public VirtualAppInfo getApp() {
        return app;
    }

    public String getMessage() {
        return message;
    }

    @Override
    public String toString() {
        return "InstallOutcome{success=" + success + ", app=" + app + ", message='" + message + "'}";
    }
}
