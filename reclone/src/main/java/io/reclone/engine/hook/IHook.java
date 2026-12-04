package io.reclone.engine.hook;

/**
 * A single installable hook.
 *
 * Every hook owns its installation and can report whether it is active, so the engine can keep
 * running when one of them cannot be applied on a particular Android release. A hook that fails
 * must never take the process down with it.
 */
public interface IHook {

    /** Stable identifier used for status reporting and duplicate detection. */
    String name();

    /** Minimum API level this hook supports; below it the hook is skipped, not failed. */
    default int minimumApiLevel() {
        return 0;
    }

    /** Attempts to install the hook. */
    boolean install();

    /** True once the hook is active. */
    boolean isInstalled();

    /** Best-effort reversal; called when a guest process tears its runtime down. */
    default void uninstall() {
    }
}
