package io.reclone.engine.diagnostics;

import android.os.Handler;
import android.os.HandlerThread;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Polls logcat from the host process and feeds the matching lines into the {@link LogStore}.
 *
 * <p>This replaces the abstract-namespace {@code LocalSocket} channel. Every process of the
 * engine prints its lines into logcat under the single tag {@link #CHANNEL_TAG}, with the payload
 * {@code label|tag|message}; the host polls that tag back, so guest ({@code :guestN}) lines arrive
 * without any IPC of our own. logcat already restricts an unprivileged app to entries written by
 * its own UID, and all guest processes share the host UID, so the poll sees exactly the engine's
 * own lines and nothing else.
 *
 * <p>Only the tags handed to the {@link TagFilter} are dumped, which also makes a virtualized
 * app's own logcat output (its {@code OkHttp}, {@code Firebase}, ... tags) visible in the Debug
 * tab: {@code Log.watchTag("SomeAppTag")}.
 *
 * <p>Shape of the loop, deliberately small:
 *
 * <ul>
 *   <li>one {@link HandlerThread} and a self-re-posting {@link Runnable} — no executor, no thread
 *       pool, no blocking queue;
 *   <li>each tick runs {@code logcat -d -v threadtime -t <window> -s <filters>} and parses its
 *       output; the window keeps the command bounded, and duplicates are removed by a bounded
 *       seen-set instead of a cursor that ASLR-dependent formatting could break;
 *   <li>the first tick only records what is already in the buffer, so the Debug tab never shows
 *       lines from an earlier session (the store is in-memory on purpose);
 *   <li>every failure degrades: no logcat binary, an exec refusal or a JVM unit test all end in
 *       {@link #isPolling()} staying false with {@link #lastError()} set, never in an exception.
 * </ul>
 */
public final class LogcatPoller {

    /** Single logcat tag used by every process, so one filter captures the whole engine. */
    public static final String CHANNEL_TAG = "RCL";

    /**
     * Tags always collected besides the engine channel.
     *
     * <p>These two are how the platform itself reports a process that died: {@code AndroidRuntime}
     * carries the Java stack trace of an uncaught exception, {@code libc} the fatal-signal line of
     * a native crash. A guest process that died for either reason left no trace anywhere — the host
     * only saw its binder go away ("The virtual process stopped unexpectedly") and the Debug tab
     * was empty, because neither tag was ever collected.
     */
    public static final String[] CRASH_TAGS = {"AndroidRuntime", "libc"};

    /**
     * Tags the engine writes with the platform logger instead of {@link Log}.
     *
     * <p>Those classes predate the engine channel, so their lines carry no {@code RCL} payload:
     * logcat only emits them when the tag is asked for explicitly, and ingest only keeps them when
     * the tag is accepted. Both sides consult this list, so one entry here is enough to capture the
     * line end to end. {@code check_log_tags} keeps it in sync with the source.
     */
    public static final String[] ENGINE_TAGS = {
            "ReCloneHook",
            "ReClonePermissions",
            "ReClonePermission",
            "ReCloneProxy",
            "ReCloneSlots",
            "ReCloneEngineBinder",
    };

    /**
     * Engine tags that are written with {@code android.util.Log} instead of {@link Log}.
     *
     * <p>{@link Log} emits everything on {@link #CHANNEL_TAG}, so it needs no entry here. But a
     * handful of engine classes still call the platform logger directly, and those lines were
     * silently invisible in the Debug tab: they carry their own tag, and {@code logcat -s} only
     * emits the tags it is given. Hook installation, permission routing and the proxy components
     * are exactly the areas worth reading when a guest misbehaves, so dropping them made a working
     * subsystem look like it had never run.
     *
     * <p>Kept as an explicit list rather than a prefix match because {@code logcat -s} takes exact
     * tags. {@code check_log_tags} in {@code tools/verify_static.sh} fails when a source file logs
     * with a tag that is missing here.
     */
    public static final String[] ENGINE_TAGS = {
            "ReCloneHook",
            "ReClonePermission",
            "ReClonePermissions",
            "ReCloneProxy",
            "ReCloneProxyService",
    };

    private static final String LOGCAT = "/system/bin/logcat";
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final long POLL_INTERVAL_MS = 600L;
    private static final int WINDOW_LINES = 400;
    private static final int SEEN_CAPACITY = 4096;
    private static final int MAX_LINE_LENGTH = 2000;

    /**
     * {@code 01-14 10:20:30.123  1234  1234 I RCL     : payload} — the {@code threadtime} layout.
     * The tag group is non-greedy so the payload keeps every colon it contains.
     */
    private static final Pattern LINE = Pattern.compile(
            "^(\\d\\d-\\d\\d)\\s+(\\d\\d:\\d\\d:\\d\\d\\.\\d+)\\s+(\\d+)\\s+(\\d+)\\s+([VDIWEFS])\\s+(.*?)\\s*:\\s?(.*)$");

    private final LogStore store;
    private final TagFilter filter;
    private final String hostLabel;
    private final Object lock = new Object();

    /** Bounded insertion-ordered set: key -> Boolean, evicting the oldest entry. */
    private final LinkedHashMap<String, Boolean> seen =
            new LinkedHashMap<String, Boolean>(256, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > SEEN_CAPACITY;
                }
            };

    private HandlerThread thread;
    private Handler handler;
    private volatile boolean running;
    private volatile boolean primed;
    private volatile String lastError;
    private volatile long polls;
    private volatile long lines;

    // Header state of the last foreign (non-engine) entry, so the continuation lines of a
    // multi-line message can be attributed to it. Only the poller thread touches these.
    private String lastForeignTag;
    private String lastForeignPid;
    private String lastForeignPriority;
    private int continuationSeq;

    public LogcatPoller(LogStore store, TagFilter filter, String hostLabel) {
        this.store = store;
        this.filter = filter;
        this.hostLabel = hostLabel == null ? "" : hostLabel;
    }

    /** Starts the poll loop. Safe to call twice; a second call is a no-op. */
    public boolean start() {
        if (store == null || running) {
            return running;
        }
        try {
            thread = new HandlerThread("reclone-logcat");
            thread.start();
            handler = new Handler(thread.getLooper());
            running = true;
            handler.post(tick);
            return true;
        } catch (Throwable error) {
            // No Looper (not an Android runtime) or the thread could not start: degrade.
            lastError = describe(error);
            running = false;
            return false;
        }
    }

    public void stop() {
        running = false;
        Handler current = handler;
        handler = null;
        if (current != null) {
            current.removeCallbacksAndMessages(null);
        }
        HandlerThread currentThread = thread;
        thread = null;
        if (currentThread != null) {
            try {
                currentThread.quitSafely();
            } catch (Throwable ignored) {
                // Already dead; nothing to stop.
            }
        }
    }

    public boolean isPolling() {
        return running;
    }

    /** How many poll cycles ran; a stuck value means the handler thread died. */
    public long pollCount() {
        return polls;
    }

    /** How many new lines were appended to the store by the poller. */
    public long lineCount() {
        return lines;
    }

    /** Last failure, or {@code null} when the poller is healthy. */
    public String lastError() {
        return lastError;
    }

    public int watchedTagCount() {
        return filter == null ? 0 : filter.size();
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            try {
                pollOnce();
            } catch (Throwable error) {
                // A throwing tick would kill the loop; remember it and keep polling.
                lastError = describe(error);
            }
            Handler current = handler;
            if (running && current != null) {
                current.postDelayed(this, POLL_INTERVAL_MS);
            }
        }
    };

    private void pollOnce() {
        List<String> command = buildCommand();
        Process process = null;
        BufferedReader reader = null;
        try {
            // Continuation lines are attributed to the entry the previous header opened, and that
            // pairing must restart with every dump.
            lastForeignTag = null;
            lastForeignPid = null;
            lastForeignPriority = null;
            continuationSeq = 0;
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            reader = new BufferedReader(new InputStreamReader(process.getInputStream(), UTF8));
            boolean first = !primed;
            int ingested = 0;
            String raw;
            while ((raw = reader.readLine()) != null) {
                if (!ingest(raw, first)) {
                    continue;
                }
                ingested++;
            }
            primed = true;
            polls++;
            lines += ingested;
            lastError = null;
        } catch (Throwable error) {
            // logcat missing or refused: report once per change instead of on every tick.
            String message = describe(error);
            if (!message.equals(lastError)) {
                lastError = message;
            }
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Throwable ignored) {
                    // Closing a dead stream is not an error worth reporting.
                }
            }
            if (process != null) {
                try {
                    process.destroy();
                } catch (Throwable ignored) {
                    // Already gone.
                }
            }
        }
    }

    private List<String> buildCommand() {
        List<String> command = new ArrayList<String>();
        command.add(LOGCAT);
        command.add("-d");
        command.add("-v");
        command.add("threadtime");
        command.add("-t");
        command.add(Integer.toString(WINDOW_LINES));
        command.add("-s");
        command.add(CHANNEL_TAG + ":V");
        // Crash reports are never optional: without them a guest that died is invisible.
        for (String crashTag : CRASH_TAGS) {
            command.add(crashTag + ":V");
        }
        // Engine classes that log with the platform logger; see ENGINE_TAGS.
        for (String engineTag : ENGINE_TAGS) {
            command.add(engineTag + ":V");
        }
        if (filter != null) {
            for (String tag : filter.watchedTags()) {
                command.add(tag + ":V");
            }
        }
        return command;
    }

    /**
     * Parses one logcat line.
     *
     * @param prime {@code true} during the first tick, where lines are recorded as already seen so
     *              the store starts empty instead of showing a previous session's buffer
     * @return {@code true} when a line was appended
     */
    private boolean ingest(String raw, boolean prime) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        Matcher matcher = LINE.matcher(raw);
        if (!matcher.matches()) {
            // A multi-line message — a Java crash trace, for example — writes its first line with a
            // logcat header and the rest without one. Dropping those lines left "FATAL EXCEPTION:
            // main" as the whole record of a dead guest process: the exception and its stack are on
            // the lines that follow.
            return ingestContinuation(raw, prime);
        }
        String date = matcher.group(1);
        String time = matcher.group(2);
        String pid = matcher.group(3);
        String tid = matcher.group(4);
        String priority = matcher.group(5);
        String tag = matcher.group(6).trim();
        String payload = matcher.group(7);

        if (filter != null && !filter.accepts(tag)) {
            return false;
        }
        rememberForeignHeader(tag, pid, priority);
        String key = date + ' ' + time + ' ' + pid + ' ' + tid + ' ' + tag + ' ' + payload;
        synchronized (lock) {
            if (seen.put(key, Boolean.TRUE) != null) {
                return false;
            }
        }
        if (prime || store == null) {
            return false;
        }
        String rendered = render(priority, pid, tag, payload);
        if (rendered == null) {
            return false;
        }
        store.append(rendered);
        return true;
    }

    /**
     * Handles a logcat line without a header, i.e. one line of a multi-line message.
     *
     * <p>Only foreign entries (crash reports, watched app tags) produce those: the engine's own
     * writer already splits every block into one payload per line. The line is attributed to the
     * tag and pid of the entry that opened the block, and de-duplicated by its position inside that
     * block so a repeated identical frame is kept while a re-read dump is not.
     */
    private boolean ingestContinuation(String raw, boolean prime) {
        if (lastForeignTag == null) {
            return false;
        }
        continuationSeq++;
        String key = "continuation|" + lastForeignPid + '|' + lastForeignTag + '|'
                + continuationSeq + '|' + raw;
        synchronized (lock) {
            if (seen.put(key, Boolean.TRUE) != null) {
                return false;
            }
        }
        if (prime || store == null) {
            return false;
        }
        store.append(format(lastForeignPriority, "pid" + lastForeignPid, lastForeignTag, raw));
        return true;
    }

    /** Remembers the entry a following continuation line belongs to. */
    private void rememberForeignHeader(String tag, String pid, String priority) {
        if (CHANNEL_TAG.equals(tag)) {
            lastForeignTag = null;
            lastForeignPid = null;
            lastForeignPriority = null;
            continuationSeq = 0;
            return;
        }
        if (!tag.equals(lastForeignTag) || !pid.equals(lastForeignPid)) {
            continuationSeq = 0;
        }
        lastForeignTag = tag;
        lastForeignPid = pid;
        lastForeignPriority = priority;
    }

    /**
     * Turns a logcat entry into the store's line format.
     *
     * <p>Engine lines carry {@code label|tag|message}; anything else is a watched app tag and is
     * labelled with its pid, because that is all logcat tells us about its process.
     */
    private String render(String priority, String pid, String tag, String payload) {
        if (payload == null) {
            return null;
        }
        String label = "pid" + pid;
        String realTag = tag;
        String message = payload;
        if (CHANNEL_TAG.equals(tag)) {
            int first = payload.indexOf('|');
            int second = first < 0 ? -1 : payload.indexOf('|', first + 1);
            if (first <= 0 || second < first) {
                // A writer older than this format, or a truncated line: keep it, unlabelled.
                return format(priority, "logcat", CHANNEL_TAG, payload);
            }
            label = payload.substring(0, first);
            realTag = payload.substring(first + 1, second);
            message = payload.substring(second + 1);
            if (label.equals(hostLabel)) {
                // The host process already appended this line when it wrote it; taking it from
                // logcat as well would show every host line twice.
                return null;
            }
        }
        return format(priority, label, realTag, message);
    }

    private static String format(String priority, String label, String tag, String message) {
        String text = message == null ? "" : message;
        if (text.length() > MAX_LINE_LENGTH) {
            text = text.substring(0, MAX_LINE_LENGTH) + "\u2026";
        }
        return System.currentTimeMillis()
                + " " + priority
                + " " + (label == null || label.isEmpty() ? "logcat" : label)
                + " " + (tag == null || tag.isEmpty() ? CHANNEL_TAG : tag)
                + ": " + text;
    }

    private static String describe(Throwable error) {
        if (error == null) {
            return "unknown";
        }
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }
}
