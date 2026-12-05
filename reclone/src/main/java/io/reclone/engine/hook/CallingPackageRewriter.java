package io.reclone.engine.hook;

/**
 * Replaces a guest package name in system-service arguments with the host package.
 *
 * <p>Guest activities are launched by swapping the {@code LaunchActivityItem}'s {@code ActivityInfo},
 * so the framework builds a {@code LoadedApk} whose application info names the virtual package.
 * The process, however, still belongs to the host UID. System services such as
 * {@code IActivityManager.getContentProvider} and {@code registerReceiverWithFeature} validate the
 * supplied caller package against that UID and reject the guest name with a {@code SecurityException}.
 * Rewriting only the caller argument keeps guest identity inside the guest while the system sees
 * the package that actually owns the process.
 */
public final class CallingPackageRewriter {

    private static final String GET_CONTENT_PROVIDER = "getContentProvider";

    private CallingPackageRewriter() {
    }

    /**
     * Rewrites the caller argument in place, if this is a guest call.
     *
     * @param args the binder arguments of the intercepted method
     * @param guestPackage virtual package the guest presents to itself
     * @param hostPackage package that owns the process and its UID
     * @param methodName intercepted system-service method
     */
    public static void rewrite(Object[] args, String guestPackage, String hostPackage,
                               String methodName) {
        if (args == null || guestPackage == null || hostPackage == null
                || guestPackage.equals(hostPackage)) {
            return;
        }
        if (GET_CONTENT_PROVIDER.equals(methodName)) {
            // IActivityManager.getContentProvider(caller, callingPackage, name, userId, stable)
            // from Q onwards. Index 1 is the validated caller; index 2 is the provider authority,
            // which is allowed to be the guest package and must not be touched.
            if (args.length > 1 && guestPackage.equals(args[1])) {
                args[1] = hostPackage;
            }
            return;
        }
        // Other caller arguments (callerPackage, callingPackage, ...) sit near the end of the
        // binder argument list. Scanning backwards avoids mistaking a MIME type or provider
        // authority for the caller.
        for (int i = args.length - 1; i >= 0; i--) {
            if (guestPackage.equals(args[i])) {
                args[i] = hostPackage;
                return;
            }
        }
    }
}
