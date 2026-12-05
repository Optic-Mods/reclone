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
 * <p><b>No files.</b> Lines live in a bounded {@link LogStore} owned by the host process, so the
 * Debug tab can never show entries left over from a previous app session, and a crash cannot
 * leave a half-written log behind. Guest processes ({@code :guestN}) cannot see that store
 * directly, so they stream their lines over a loopback {@link LogChannel} to the host, which
 * merges them into one timeline in arrival order.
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

    private static final Object LOCK = new Object();
    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();

    private static volatile String sProcess = "app";
    private static volatile boolean sInstalled;
    private static volatile boolean sHost;
    private static volatile String sChannel;
    private static volatile LogStore sStore;
    private static volatile LogChannel.Server sServer;
    private static volatile LogChannel.Client sClient;

    private Log() {
    }

    /**
     * Binds diagnostics for this process. Safe to call repeatedly and from any process.
     *
     * <p>The process that owns the UI creates the store and opens the loopback server; every
     * other process (the guests) connects as a client and streams into it. A failure only
     * degrades diagnostics, never throws.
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
                int uid = currentUid();
                sChannel = LogChannel.name(uid);
                if (isHostProcess(app)) {
                    LogStore store = new LogStore();
                    LogChannel.Server server = new LogChannel.Server();
                    boolean bound = server.start(sChannel, store);
                    sStore = store;
                    sHost = true;
                    if (bound) {
                        sServer = server;
                    }
                    discardLegacyLogs(app);
                    i(TAG, "diagnostics active for process " + sProcess
                            + " (in-memory, host, channel=" + sChannel + " bound=" + bound + ")");
                } else {
                    LogChannel.Client client = new LogChannel.Client();
                    client.start(sChannel);
                    sClient = client;
                    i(TAG, "diagnostics active for process " + sProcess
                            + " (in-memory, guest, streaming to " + sChannel + ")");
                }
            } catch (Throwable error) {
                android.util.Log.w(TAG, "diagnostics unavailable", error);
            }
        }
    }

    public static boolean isInstalled() {
        return sInstalled;
    }

    /** True when this process owns the store and the loopback server. */
    public static boolean isHost() {
        return sHost;
    }

    /** Process label used in every line, e.g. {@code app} or {@code guest0}. */
    public static String processName() {
        return sProcess;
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
     * <p>Used by the Debug tab, which streams instead of re-reading on a timer. Lines may arrive
     * on a socket reader thread, so observers must be cheap and thread-safe.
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
        // Always mirror to logcat so the behaviour is unchanged for anyone with adb.
        try {
            android.util.Log.println(priority, tag == null ? TAG : tag, message == null ? "" : message);
            if (error != null) {
                android.util.Log.println(priority, tag == null ? TAG : tag, getStackTraceString(error));
            }
        } catch (Throwable ignored) {
            // Logging must never be the reason something fails.
        }

        // One line per entry: the channel is line-delimited and the Debug tab renders text,
        // so a stack trace becomes readable lines instead of one blob.
        String block = format(priority, tag, message, error);
        LogStore store = sStore;
        if (store != null) {
            for (String line : block.split("\n")) {
                store.append(line);
            }
        } else {
            LogChannel.Client client = sClient;
            if (client != null) {
                for (String line : block.split("\n")) {
                    client.offer(line);
                }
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

    private static String format(int priority, String tag, String message, Throwable error) {
        StringBuilder builder = new StringBuilder(160);
        builder.append(System.currentTimeMillis())
                .append(' ')
                .append(levelLetter(priority))
                .append(' ')
                .append(sProcess)
                .append(' ')
                .append(tag == null ? TAG : tag)
                .append(": ")
                .append(message == null ? "" : message);
        if (error != null) {
            builder.append('\n').append(getStackTraceString(error));
        }
        return builder.toString();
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

    private static int currentUid() {
        try {
            return android.os.Process.myUid();
        } catch (Throwable ignored) {
            // Not an Android runtime (unit tests): a fixed name keeps the channel deterministic.
            return 0;
        }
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
        LogChannel.Client client = sClient;
        StringBuilder out = new StringBuilder();
        out.append("process: ").append(sProcess).append('\n');
        out.append("mode: ").append(sHost ? "host (in-memory)" : "guest (streaming)").append('\n');
        out.append("channel: ").append(sChannel).append('\n');
        if (store != null) {
            out.append("lines: ").append(store.size())
                    .append(" / ").append(LogStore.DEFAULT_CAPACITY).append('\n');
            out.append("evicted: ").append(store.dropped()).append('\n');
        }
        if (client != null) {
            out.append("connected: ").append(client.isConnected()).append('\n');
            out.append("dropped: ").append(client.dropped()).append('\n');
        }
        out.append("server: ").append(sServer != null && sServer.isRunning()).append('\n');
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
