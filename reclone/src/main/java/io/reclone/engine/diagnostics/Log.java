package io.reclone.engine.diagnostics;

import android.content.Context;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-memory drop-in for {@code android.util.Log}.
 *
 * <p>Engine code imports this class instead of {@code android.util.Log}, so every existing log
 * call — including the ones inside catch blocks — reaches the Debug tab. Nothing changes at the
 * call site.
 *
 * <p><b>No files, one channel.</b> Lines live in a bounded {@link LogStore} owned by the host
 * process, so the Debug tab can never show entries left over from a previous app session, and a
 * crash cannot leave a half-written log behind.
 *
 * <p><b>Transport is logcat.</b> Every process prints its lines into logcat under the single tag
 * {@link LogcatPoller#CHANNEL_TAG} as {@code label|tag|message}. The host process appends its own
 * lines to the store directly and runs a {@link LogcatPoller}, which reads the tag back and adds
 * the {@code :guestN} lines. That replaced an abstract-namespace {@code LocalSocket} server: a
 * failed {@code bind} used to drop every guest line silently, while logcat is already the
 * platform's own path for a process's output and needs no permission for its own UID.
 *
 * <p><b>Only the tags it is given.</b> {@link #watchTag(String)} adds a tag to the dump set, so a
 * virtualized app's own logcat output can be followed without capturing the whole device log;
 * see {@link TagFilter}.
 *
 * <p>Deliberately contains <b>no</b> uncaught-exception handler: installing one would replace the
 * handler a virtualized app sets for itself and break its own crash reporting. Failures are
 * captured by try/catch in the engine and written here.
 */
public final class Log {

    public static final int VERBOSE = 2;
    public static final int DEBUG = 3;
    public static final int INFO = 4;
    public static final int WARN = 5;
    public static final int ERROR = 6;

    private static final String TAG = "ReCloneLog";
    private static final int MAX_READ_LINES = 4000;
    private static final int MAX_MESSAGE_LENGTH = 2000;

    private static final Object LOCK = new Object();
    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();
    private static final TagFilter FILTER = new TagFilter();

    private static volatile String sProcess = "app";
    private static volatile boolean sInstalled;
    private static volatile boolean sHost;
    private static volatile LogStore sStore;
    private static volatile LogcatPoller sPoller;

    private Log() {
    }

    /**
     * Binds diagnostics for this process. Safe to call repeatedly and from any process.
     *
     * <p>The process that owns the UI creates the store and starts the logcat poller; every other
     * process (the guests) only writes into logcat, and the host's poller picks those lines up. A
     * failure only degrades diagnostics, never throws.
     */
    public static void install(Context context) {
        if (context == null || sInstalled) {
            return;
        }
        synchronized (LOCK) {
            if (sInstalled) {
                return;
            }
            try {
                Context app = context.getApplicationContext();
                sProcess = sanitize(currentProcessName(app));
                sInstalled = true;
                if (isHostProcess(app)) {
                    LogStore store = new LogStore();
                    sStore = store;
                    sHost = true;
                    discardLegacyLogs(app);
                    LogcatPoller poller = new LogcatPoller(store, FILTER, sProcess);
                    boolean polling = poller.start();
                    if (polling) {
                        sPoller = poller;
                    }
                    i(TAG, "diagnostics active for process " + sProcess
                            + " (in-memory, host, logcat tag=" + LogcatPoller.CHANNEL_TAG
                            + " polling=" + polling + ")");
                } else {
                    i(TAG, "diagnostics active for process " + sProcess
                            + " (logcat tag=" + LogcatPoller.CHANNEL_TAG
                            + ", host polls it back)");
                }
            } catch (Throwable error) {
                android.util.Log.w(TAG, "diagnostics unavailable", error);
            }
        }
    }

    public static boolean isInstalled() {
        return sInstalled;
    }

    /** True when this process owns the store and the logcat poller. */
    public static boolean isHost() {
        return sHost;
    }

    /** Process label used in every line, e.g. {@code main} or {@code guest0}. */
    public static String processName() {
        return sProcess;
    }

    // ---------------------------------------------------------------- tag selection

    /**
     * Adds a logcat tag to the dump set (the virtualized app's own tags, or a library's).
     *
     * <p>Only tags handed over this way are collected; the engine channel is always collected.
     * A trailing {@code *} makes the entry a prefix match, e.g. {@code "com.example.*"}.
     */
    public static void watchTag(String tag) {
        FILTER.watch(tag);
    }

    /** Adds several tags at once. */
    public static void watchTags(List<String> tags) {
        FILTER.watchAll(tags);
    }

    /** Stops collecting one tag. The engine channel itself cannot be removed. */
    public static boolean unwatchTag(String tag) {
        return FILTER.unwatch(tag);
    }

    /** Collected tags, for the engine-status screen. */
    public static List<String> watchedTags() {
        return FILTER.watchedTags();
    }

    /** Drops every watched tag, leaving only engine lines. */
    public static void clearTags() {
        FILTER.clear();
    }

    // ---------------------------------------------------------------- android.util.Log surface

    public static void v(String tag, String message) {
        write(VERBOSE, tag, message, null);
    }

    public static void v(String tag, String message, Throwable error) {
        write(VERBOSE, tag, message, error);
    }

    public static void d(String tag, String message) {
        write(DEBUG, tag, message, null);
    }

    public static void d(String tag, String message, Throwable error) {
        write(DEBUG, tag, message, error);
    }

    public static void i(String tag, String message) {
        write(INFO, tag, message, null);
    }

    public static void i(String tag, String message, Throwable error) {
        write(INFO, tag, message, error);
    }

    public static void w(String tag, String message) {
        write(WARN, tag, message, null);
    }

    public static void w(String tag, String message, Throwable error) {
        write(WARN, tag, message, error);
    }

    public static void e(String tag, String message) {
        write(ERROR, tag, message, null);
    }

    public static void e(String tag, String message, Throwable error) {
        write(ERROR, tag, message, error);
    }

    public static void wtf(String tag, String message) {
        write(ERROR, tag, message, null);
    }

    public static void wtf(String tag, String message, Throwable error) {
        write(ERROR, tag, message, error);
    }

    public static boolean isLoggable(String tag, int level) {
        return true;
    }

    public static int println(int priority, String tag, String message) {
        write(priority, tag, message, null);
        return 0;
    }

    public static String getStackTraceString(Throwable error) {
        if (error == null) {
            return "";
        }
        java.io.StringWriter writer = new java.io.StringWriter();
        error.printStackTrace(new java.io.PrintWriter(writer));
        return writer.toString();
    }

    // ---------------------------------------------------------------- reading / lifecycle

    /**
     * Every process's log merged into one timeline, oldest first.
     *
     * @param maxLines how many trailing lines to return
     */
    public static String readAll(Context context, int maxLines) {
        LogStore store = sStore;
        if (store == null) {
            // A guest process: its lines belong to the host's store, and the UI only runs there.
            return "";
        }
        int limit = maxLines <= 0 ? MAX_READ_LINES : maxLines;
        return store.text(limit);
    }

    /**
     * Subscribes to diagnostics: the backlog immediately, then every new line.
     *
     * <p>Used by the Debug tab, which streams instead of re-reading on a timer. Lines arrive on
     * the poller's handler thread, so observers must be cheap and thread-safe.
     */
    public static LogStore.Handle observe(LogStore.Observer observer) {
        LogStore store = sStore;
        if (store == null || observer == null) {
            return new LogStore.Handle() {
                @Override
                public void close() {
                    // Nothing was registered.
                }
            };
        }
        // Self-heal: a poller that died (or was stopped) must not leave the Debug tab silent for
        // every guest line while the host's own lines keep arriving.
        if (!isPolling()) {
            restartLogcatPolling();
        }
        return store.observe(observer);
    }

    /** Empties the buffer. Used by the Debug tab; nothing on disk to delete any more. */
    public static void clear(Context context) {
        LogStore store = sStore;
        if (store == null) {
            return;
        }
        store.clear();
        i(TAG, "log cleared");
    }

    /** Restarts the poller, e.g. after it reported a transient failure. */
    public static boolean restartLogcatPolling() {
        LogStore store = sStore;
        if (store == null) {
            return false;
        }
        synchronized (LOCK) {
            LogcatPoller current = sPoller;
            if (current != null && current.isPolling()) {
                return true;
            }
            if (current != null) {
                current.stop();
            }
            LogcatPoller poller = new LogcatPoller(store, FILTER, sProcess);
            boolean started = poller.start();
            sPoller = started ? poller : null;
            return started;
        }
    }

    public static void stopLogcatPolling() {
        synchronized (LOCK) {
            LogcatPoller poller = sPoller;
            if (poller != null) {
                poller.stop();
            }
            sPoller = null;
        }
    }

    /** True when the host poller is running; a guest always reports {@code false}. */
    public static boolean isPolling() {
        LogcatPoller poller = sPoller;
        return poller != null && poller.isPolling();
    }

    public static void addListener(Runnable listener) {
        if (listener != null && !LISTENERS.contains(listener)) {
            LISTENERS.add(listener);
        }
    }

    public static void removeListener(Runnable listener) {
        LISTENERS.remove(listener);
    }

    // ---------------------------------------------------------------- writing

    private static void write(int priority, String tag, String message, Throwable error) {
        String realTag = tag == null || tag.isEmpty() ? TAG : tag;
        String label = sProcess;

        // A block becomes one line per entry: logcat is line-oriented, and the Debug tab renders
        // text, so a stack trace arrives as readable lines instead of one unparsable blob.
        for (String line : lines(message, error)) {
            emit(priority, label, realTag, line);
            LogStore store = sStore;
            if (sHost && store != null) {
                // The host writes straight into the store; the poller drops the logcat echo of
                // host-labelled lines, so the same entry never appears twice.
                store.append(format(priority, label, realTag, line));
            }
        }

        for (Runnable listener : LISTENERS) {
            try {
                listener.run();
            } catch (Throwable ignored) {
                // A broken observer must not break logging.
            }
        }
    }

    /** Prints one payload into logcat; the poller reads it back for the other processes. */
    private static void emit(int priority, String label, String tag, String line) {
        try {
            android.util.Log.println(priority, LogcatPoller.CHANNEL_TAG,
                    label + '|' + tag + '|' + truncate(line));
        } catch (Throwable ignored) {
            // Not an Android runtime, or the platform log is unavailable: never fail a caller.
        }
    }

    private static List<String> lines(String message, Throwable error) {
        StringBuilder block = new StringBuilder(160);
        block.append(message == null ? "" : message);
        if (error != null) {
            if (block.length() > 0) {
                block.append('\n');
            }
            block.append(getStackTraceString(error));
        }
        String[] split = block.toString().split("\n");
        java.util.ArrayList<String> out = new java.util.ArrayList<String>(split.length);
        for (String line : split) {
            out.add(truncate(line));
        }
        return out;
    }

    private static String truncate(String line) {
        if (line == null) {
            return "";
        }
        return line.length() <= MAX_MESSAGE_LENGTH
                ? line
                : line.substring(0, MAX_MESSAGE_LENGTH) + "\u2026";
    }

    /**
     * Store line format. The poller renders guest lines with the same layout, so the Debug tab is
     * one timeline regardless of which process produced a line.
     */
    private static String format(int priority, String label, String tag, String message) {
        return System.currentTimeMillis()
                + " " + levelLetter(priority)
                + " " + label
                + " " + tag
                + ": " + (message == null ? "" : message);
    }

    private static char levelLetter(int priority) {
        switch (priority) {
            case VERBOSE:
                return 'V';
            case DEBUG:
                return 'D';
            case INFO:
                return 'I';
            case WARN:
                return 'W';
            case ERROR:
                return 'E';
            default:
                return 'I';
        }
    }

    /** The UI process is the one named after the package; every {@code :guestN} is a client. */
    private static boolean isHostProcess(Context context) {
        try {
            String name = android.app.Application.getProcessName();
            if (name != null && !name.isEmpty()) {
                return name.equals(context.getPackageName());
            }
        } catch (Throwable ignored) {
            // API guard; minSdk 28 exposes it, but never fail because of a log label.
        }
        return true;
    }

    /**
     * Deletes the log files written by the previous file-based implementation.
     *
     * <p>Without this, an upgraded install keeps a directory of old {@code .log} files that
     * nothing writes or reads any more — exactly the stale data the in-memory store exists to
     * eliminate. Runs once per host start and ignores every failure.
     */
    private static void discardLegacyLogs(Context context) {
        try {
            java.io.File directory = new java.io.File(context.getFilesDir(), "diagnostics");
            java.io.File[] files = directory.listFiles();
            if (files != null) {
                for (java.io.File file : files) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
            //noinspection ResultOfMethodCallIgnored
            directory.delete();
        } catch (Throwable ignored) {
            // Nothing to clean up, or storage is read-only: never fail boot for this.
        }
    }

    private static String currentProcessName(Context context) {
        try {
            String name = android.app.Application.getProcessName();
            if (name != null && !name.isEmpty()) {
                return name;
            }
        } catch (Throwable ignored) {
            // API guard; minSdk 28 exposes it, but never fail because of a log label.
        }
        return context.getPackageName();
    }

    /** Short process label: {@code io.reclone:guest0} becomes {@code guest0}. */
    private static String sanitize(String process) {
        String label = process == null ? "app" : process;
        int colon = label.indexOf(':');
        if (colon >= 0 && colon + 1 < label.length()) {
            label = label.substring(colon + 1);
        } else {
            label = "main";
        }
        StringBuilder safe = new StringBuilder(label.length());
        for (int index = 0; index < label.length(); index++) {
            char character = label.charAt(index);
            safe.append(Character.isLetterOrDigit(character) ? character : '_');
        }
        return safe.length() == 0 ? "app" : safe.toString();
    }

    /** Human-readable header shown at the top of the Debug tab. */
    public static String describe(Context context) {
        LogStore store = sStore;
        LogcatPoller poller = sPoller;
        StringBuilder out = new StringBuilder();
        out.append("process: ").append(sProcess).append('\n');
        out.append("mode: ").append(sHost ? "host (in-memory)" : "guest (via logcat)").append('\n');
        out.append("logcat tag: ").append(LogcatPoller.CHANNEL_TAG).append('\n');
        out.append("polling: ").append(poller != null && poller.isPolling()).append('\n');
        if (poller != null) {
            out.append("polls: ").append(poller.pollCount()).append('\n');
            out.append("ingested: ").append(poller.lineCount()).append('\n');
            String error = poller.lastError();
            if (error != null) {
                out.append("poller error: ").append(error).append('\n');
            }
        }
        out.append("watched tags: ").append(FILTER.size());
        if (FILTER.size() > 0) {
            out.append(" (").append(join(FILTER.watchedTags())).append(')');
        }
        out.append('\n');
        if (store != null) {
            out.append("lines: ").append(store.size())
                    .append(" / ").append(LogStore.DEFAULT_CAPACITY).append('\n');
            out.append("evicted: ").append(store.dropped()).append('\n');
        }
        return out.toString();
    }

    private static String join(List<String> tags) {
        StringBuilder out = new StringBuilder();
        for (String tag : tags) {
            if (out.length() > 0) {
                out.append(", ");
            }
            out.append(tag);
        }
        return out.toString();
    }

    /** Backlog snapshot without subscribing. */
    public static List<String> snapshot(int maxLines) {
        LogStore store = sStore;
        if (store == null) {
            return java.util.Collections.emptyList();
        }
        return store.snapshot(maxLines);
    }
}
