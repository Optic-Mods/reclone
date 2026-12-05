package io.reclone.engine.diagnostics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The set of logcat tags this logger is allowed to dump.
 *
 * <p>The engine no longer receives guest lines over a socket. Instead every process prints into
 * logcat under {@link LogcatPoller#CHANNEL_TAG} and the host polls it back. logcat hands an app
 * everything written by its own UID, which is why the poll is narrowed here rather than in the
 * platform: the logger only keeps the tags it has been given.
 *
 * <p>Three kinds of tag are accepted:
 *
 * <ul>
 *   <li>{@link LogcatPoller#CHANNEL_TAG} — the engine's own channel, always captured. Its payload
 *       carries the process label and the real tag, so it needs no filter entry;
 *   <li>{@link LogcatPoller#CRASH_TAGS} — the platform's own crash reports ({@code AndroidRuntime},
 *       {@code libc}), also always captured: they are the only record of why a guest process died;
 *   <li>tags added through {@link #watch(String)} — the virtualized app's own tags. This is what
 *       makes a guest app's logcat output visible in the Debug tab instead of only engine lines.
 * </ul>
 *
 * <p>A watched entry ending in {@code *} is a prefix match ({@code "com.example.*"}), which is the
 * only practical way to follow an app whose tags are generated at runtime.
 *
 * <p>Thread-safe: the writer threads and the poller thread share one instance.
 */
public final class TagFilter {

    /** The watch list is passed to logcat as arguments, so it stays bounded. */
    private static final int MAX_WATCHED = 32;

    private final Object lock = new Object();
    private final Set<String> watched = new LinkedHashSet<>();

    /** True when [tag] may be dumped: the engine channel, a crash report, or a watched tag. */
    public boolean accepts(String tag) {
        if (tag == null || tag.isEmpty()) {
            return false;
        }
        if (LogcatPoller.CHANNEL_TAG.equals(tag)) {
            return true;
        }
        for (String crashTag : LogcatPoller.CRASH_TAGS) {
            if (crashTag.equals(tag)) {
                return true;
            }
        }
        // Engine classes that write with the platform logger: still the engine's own output, and
        // the poller already asks logcat for these tags, so ingest must not drop them again.
        for (String engineTag : LogcatPoller.ENGINE_TAGS) {
            if (engineTag.equals(tag)) {
                return true;
            }
        }
        synchronized (lock) {
            if (watched.contains(tag)) {
                return true;
            }
            for (String entry : watched) {
                if (entry.length() > 1 && entry.endsWith("*")) {
                    String prefix = entry.substring(0, entry.length() - 1);
                    if (tag.startsWith(prefix)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Adds one tag (or {@code "prefix*"}) to the dump set. Repeated calls are harmless. */
    public void watch(String tag) {
        String value = sanitize(tag);
        if (value.isEmpty()) {
            return;
        }
        synchronized (lock) {
            if (!watched.contains(value) && watched.size() >= MAX_WATCHED) {
                // The watch list becomes the logcat filter argv, so it needs a ceiling: the oldest
                // entry is dropped, which keeps the most recently launched apps visible.
                java.util.Iterator<String> iterator = watched.iterator();
                if (iterator.hasNext()) {
                    iterator.next();
                    iterator.remove();
                }
            }
            watched.add(value);
        }
    }

    /** Adds every tag in {@code tags}. */
    public void watchAll(List<String> tags) {
        if (tags == null) {
            return;
        }
        for (String tag : tags) {
            watch(tag);
        }
    }

    /** Stops dumping one tag. The engine channel cannot be unwatched. */
    public boolean unwatch(String tag) {
        String value = sanitize(tag);
        synchronized (lock) {
            return watched.remove(value);
        }
    }

    /** Drops every watched tag, leaving only the engine channel. */
    public void clear() {
        synchronized (lock) {
            watched.clear();
        }
    }

    /** Snapshot of the watched tags, used to build the logcat filter specification. */
    public List<String> watchedTags() {
        synchronized (lock) {
            return Collections.unmodifiableList(new ArrayList<>(watched));
        }
    }

    public int size() {
        synchronized (lock) {
            return watched.size();
        }
    }

    /** Tags are handed to an exec argv, so whitespace and separators are rejected. */
    private static String sanitize(String tag) {
        if (tag == null) {
            return "";
        }
        String trimmed = tag.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        StringBuilder safe = new StringBuilder(trimmed.length());
        for (int index = 0; index < trimmed.length(); index++) {
            char character = trimmed.charAt(index);
            boolean allowed = Character.isLetterOrDigit(character)
                    || character == '.' || character == '_' || character == '-'
                    || character == ':' || character == '*';
            if (allowed) {
                safe.append(character);
            }
        }
        return safe.toString();
    }
}
