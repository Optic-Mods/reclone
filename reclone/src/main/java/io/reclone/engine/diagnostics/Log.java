package io.reclone.engine.diagnostics;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * File-backed drop-in for {@code android.util.Log}.
 *
 * <p>Engine code imports this class instead of {@code android.util.Log}, so every existing log
 * call — including the ones inside catch blocks — is written to a file the host can read and
 * share. Nothing else changes at the call site.
 *
 * <p>Each process writes its own file. Guest processes ({@code :guestN}) are separate processes
 * with the same UID, so they can append to the same directory; {@link #readAll} merges every file
 * back into one timeline ordered by the timestamp each line carries. That is how the host sees
 * guest logs without adb.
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
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final long MAX_FILE_BYTES = 1024L * 1024L;
    private static final int MAX_READ_LINES = 4000;
    private static final int TAIL_BYTES = 512 * 1024;

    private static final Object LOCK = new Object();
    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();

    private static volatile File sDirectory;
    private static volatile File sFile;
    private static volatile String sProcess = "app";
    private static volatile boolean sInstalled;

    private Log() {
    }

    /**
     * Binds the logger to the app's private storage. Safe to call repeatedly and from any
     * process; a failure only disables file output, never throws.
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
                File directory = new File(app.getFilesDir(), "diagnostics");
                if (!directory.isDirectory() && !directory.mkdirs()) {
                    android.util.Log.w(TAG, "diagnostics directory could not be created");
                    return;
                }
                sDirectory = directory;
                sProcess = currentProcessName(app);
                sFile = new File(directory, "engine-" + sanitize(sProcess) + ".log");
                sInstalled = true;
                i(TAG, "diagnostics active for process " + sProcess);
            } catch (Throwable error) {
                android.util.Log.w(TAG, "diagnostics unavailable", error);
            }
        }
    }

    public static boolean isInstalled() {
        return sInstalled;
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
        Context app = context == null ? null : context.getApplicationContext();
        File directory = sDirectory;
        if (directory == null && app != null) {
            File candidate = new File(app.getFilesDir(), "diagnostics");
            if (candidate.isDirectory()) {
                directory = candidate;
            }
        }
        if (directory == null) {
            return "";
        }
        File[] files = directory.listFiles();
        if (files == null || files.length == 0) {
            return "";
        }
        int limit = maxLines <= 0 ? MAX_READ_LINES : maxLines;
        List<TimedLine> merged = new ArrayList<>();
        long sequence = 0;
        for (File file : files) {
            if (!file.isFile() || !file.getName().endsWith(".log")) {
                continue;
            }
            long inherited = 0L;
            for (String line : tailLines(file, limit)) {
                long stamp = leadingTimestamp(line);
                if (stamp > 0L) {
                    inherited = stamp;
                }
                merged.add(new TimedLine(inherited, sequence++, line));
            }
        }
        Collections.sort(merged, TIME_ORDER);
        int from = Math.max(0, merged.size() - limit);
        StringBuilder out = new StringBuilder(merged.size() * 48);
        for (int index = from; index < merged.size(); index++) {
            out.append(merged.get(index).line).append('\n');
        }
        return out.toString();
    }

    /** Deletes every process log. Used by the Debug tab. */
    public static void clear(Context context) {
        Context app = context == null ? null : context.getApplicationContext();
        File directory = sDirectory;
        if (directory == null && app != null) {
            directory = new File(app.getFilesDir(), "diagnostics");
        }
        if (directory == null) {
            return;
        }
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
        i(TAG, "log files cleared");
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
        String line = format(priority, tag, message, error);
        // Always mirror to logcat so the behaviour is unchanged for anyone with adb.
        try {
            android.util.Log.println(priority, tag == null ? TAG : tag, message == null ? "" : message);
            if (error != null) {
                android.util.Log.println(priority, tag == null ? TAG : tag, getStackTraceString(error));
            }
        } catch (Throwable ignored) {
            // Logging must never be the reason something fails.
        }
        File file = sFile;
        if (file != null) {
            append(file, line);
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
                .append(message == null ? "" : message)
                .append('\n');
        if (error != null) {
            builder.append(getStackTraceString(error));
            if (builder.charAt(builder.length() - 1) != '\n') {
                builder.append('\n');
            }
        }
        return builder.toString();
    }

    private static void append(File file, String block) {
        synchronized (LOCK) {
            try {
                if (file.length() > MAX_FILE_BYTES) {
                    File previous = new File(file.getParentFile(), file.getName() + ".1");
                    //noinspection ResultOfMethodCallIgnored
                    previous.delete();
                    //noinspection ResultOfMethodCallIgnored
                    file.renameTo(previous);
                }
                FileOutputStream out = new FileOutputStream(file, true);
                try {
                    out.write(block.getBytes(UTF8));
                    out.flush();
                } finally {
                    out.close();
                }
            } catch (Throwable ignored) {
                // Storage full or revoked: keep running, logcat still has the line.
            }
        }
    }

    private static List<String> tailLines(File file, int maxLines) {
        List<String> lines = new ArrayList<>();
        RandomAccessFile handle = null;
        try {
            handle = new RandomAccessFile(file, "r");
            long length = handle.length();
            long chunk = Math.min(length, TAIL_BYTES);
            byte[] data = new byte[(int) chunk];
            handle.seek(length - chunk);
            handle.readFully(data);
            String text = new String(data, UTF8);
            String[] split = text.split("\n");
            int start = Math.max(0, split.length - maxLines);
            for (int index = start; index < split.length; index++) {
                if (!split[index].isEmpty()) {
                    lines.add(split[index]);
                }
            }
        } catch (Throwable ignored) {
            // Unreadable file: contribute nothing rather than breaking the whole log view.
        } finally {
            if (handle != null) {
                try {
                    handle.close();
                } catch (Throwable ignored) {
                    // Nothing useful to do.
                }
            }
        }
        return lines;
    }

    private static long leadingTimestamp(String line) {
        int index = 0;
        int length = line.length();
        while (index < length && Character.isDigit(line.charAt(index))) {
            index++;
        }
        if (index == 0 || index >= length || line.charAt(index) != ' ') {
            return 0L;
        }
        try {
            return Long.parseLong(line.substring(0, index));
        } catch (NumberFormatException error) {
            return 0L;
        }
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

    /** File-safe process label: {@code io.reclone:guest0} becomes {@code guest0}. */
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
        StringBuilder out = new StringBuilder();
        out.append("process: ").append(sProcess).append('\n');
        out.append("installed: ").append(sInstalled).append('\n');
        File directory = sDirectory;
        if (directory != null) {
            File[] files = directory.listFiles();
            int count = files == null ? 0 : files.length;
            out.append("log files: ").append(count).append('\n');
            if (files != null) {
                long total = 0;
                for (File file : files) {
                    total += file.length();
                }
                out.append("total size: ").append(total / 1024).append(" KB\n");
            }
        }
        out.append("time: ").append(timestamp()).append('\n');
        return out.toString();
    }

    private static String timestamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
    }

    private static final Comparator<TimedLine> TIME_ORDER = new Comparator<TimedLine>() {
        @Override
        public int compare(TimedLine left, TimedLine right) {
            if (left.timestamp != right.timestamp) {
                return left.timestamp < right.timestamp ? -1 : 1;
            }
            if (left.sequence != right.sequence) {
                return left.sequence < right.sequence ? -1 : 1;
            }
            return 0;
        }
    };

    private static final class TimedLine {
        final long timestamp;
        final long sequence;
        final String line;

        TimedLine(long timestamp, long sequence, String line) {
            this.timestamp = timestamp;
            this.sequence = sequence;
            this.line = line;
        }
    }
}
