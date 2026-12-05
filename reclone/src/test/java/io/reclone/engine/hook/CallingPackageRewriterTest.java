package io.reclone.engine.hook;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** JVM tests for the binder-argument rewrite that keeps guest calls valid against the host UID. */
public class CallingPackageRewriterTest {

    private static final String GUEST = "com.guest.app";
    private static final String HOST = "io.reclone";

    @Test
    public void getContentProviderRewritesOnlyTheCallingPackage() {
        Object[] args = {new Object(), GUEST, GUEST + ".provider", 0, true};

        CallingPackageRewriter.rewrite(args, GUEST, HOST, "getContentProvider");

        assertEquals(HOST, args[1]);
        assertEquals(GUEST + ".provider", args[2]);
    }

    @Test
    public void registerReceiverWithFeatureRewritesCallerPackage() {
        Object[] args = {new Object(), GUEST, null, null, new Object(), new Object(), null, 0, 3};

        CallingPackageRewriter.rewrite(args, GUEST, HOST, "registerReceiverWithFeature");

        assertEquals(HOST, args[1]);
    }

    @Test
    public void bindServiceRewritesTheTrailingCallingPackage() {
        Object[] args = {new Object(), new Object(), new Object(), "type/provider", new Object(),
                4, GUEST, 0};

        CallingPackageRewriter.rewrite(args, GUEST, HOST, "bindService");

        assertEquals(HOST, args[6]);
        assertEquals("type/provider", args[3]);
    }

    @Test
    public void unrelatedArgumentsAreUntouched() {
        Object[] args = {GUEST + ".provider", 0, null};

        CallingPackageRewriter.rewrite(args, GUEST, HOST, "someOtherCall");

        assertEquals(GUEST + ".provider", args[0]);
    }

    @Test
    public void noRewriteWithoutAGuestIdentity() {
        Object[] args = {GUEST, GUEST};

        CallingPackageRewriter.rewrite(args, GUEST, GUEST, "getContentProvider");
        assertEquals(GUEST, args[1]);

        CallingPackageRewriter.rewrite(null, GUEST, HOST, "getContentProvider");
        CallingPackageRewriter.rewrite(args, null, HOST, "getContentProvider");
        assertEquals(GUEST, args[1]);
    }
}
