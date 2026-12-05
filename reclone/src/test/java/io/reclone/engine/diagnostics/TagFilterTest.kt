package io.reclone.engine.diagnostics

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tag whitelist is what keeps the logcat poll from capturing the whole device log: the engine
 * channel is always accepted, everything else only after it was handed over.
 */
class TagFilterTest {

    @Test
    fun engineChannelIsAlwaysAccepted() {
        val filter = TagFilter()
        assertTrue(filter.accepts(LogcatPoller.CHANNEL_TAG))
    }

    @Test
    fun unknownTagsAreRejected() {
        val filter = TagFilter()
        assertFalse(filter.accepts("OkHttp"))
        assertFalse(filter.accepts(""))
        assertFalse(filter.accepts(null))
    }

    @Test
    fun watchedTagIsAcceptedUntilUnwatched() {
        val filter = TagFilter()
        filter.watch("OkHttp")

        assertTrue(filter.accepts("OkHttp"))
        assertTrue(filter.unwatch("OkHttp"))
        assertFalse(filter.accepts("OkHttp"))
    }

    @Test
    fun trailingStarIsAPrefixMatch() {
        val filter = TagFilter()
        filter.watch("com.example.*")

        assertTrue(filter.accepts("com.example.one"))
        assertTrue(filter.accepts("com.example"))
        assertFalse(filter.accepts("org.other"))
        assertTrue(filter.watchedTags().contains("com.example.*"))
    }

    @Test
    fun separatorsAreStrippedBecauseTagsBecomeExecArguments() {
        val filter = TagFilter()
        filter.watch("bad tag; rm -rf /")

        assertFalse(filter.watchedTags().any { it.contains(' ') || it.contains(';') || it.contains('/') })
        assertTrue(filter.accepts("badtagrm-rf"))
    }

    @Test
    fun clearLeavesOnlyTheEngineChannel() {
        val filter = TagFilter()
        filter.watch("One")
        filter.watch("Two")

        filter.clear()

        assertFalse(filter.accepts("One"))
        assertTrue(filter.accepts(LogcatPoller.CHANNEL_TAG))
    }

    @Test
    fun crashReportsAreAlwaysAccepted() {
        val filter = TagFilter()

        for (tag in LogcatPoller.CRASH_TAGS) {
            assertTrue(tag, filter.accepts(tag))
        }
        // Only the exact tags: a lookalike is still an app tag and needs watch().
        assertFalse(filter.accepts("AndroidRuntimeInit"))
    }
}
