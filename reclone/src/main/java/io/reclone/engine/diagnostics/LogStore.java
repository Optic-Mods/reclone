package io.reclone.engine.diagnostics;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-memory log buffer owned by the host process.
 *
 * <p>This replaces the per-process log files. Nothing is written to disk, so the Debug tab can
 * never show lines left over from a previous app session: the buffer starts empty when the host
 * process starts and is gone when it dies. A bounded ring keeps memory flat no matter how much
 * the engine logs.
 *
 * <p>Subscribers get the backlog once and then each new line, which is what lets the Debug tab
 * stream instead of polling.
 */
public final class LogStore {

    public static final int DEFAULT_CAPACITY = 4000;

    /** Receives diagnostics: the backlog first, then live lines. */
    public interface Observer {
        void onSnapshot(List<String> lines);

        void onLine(String line);
    }

    /** Unsubscribes an observer. Closing twice is harmless. */
    public interface Handle extends AutoCloseable {
        @Override
        void close();
    }

    private final Object lock = new Object();
    private final Deque<String> lines = new ArrayDeque<>();
    private final CopyOnWriteArrayList<Registration> observers = new CopyOnWriteArrayList<>();
    private final int capacity;
    private long dropped;

    public LogStore() {
        this(DEFAULT_CAPACITY);
    }

    public LogStore(int capacity) {
        this.capacity = capacity <= 0 ? DEFAULT_CAPACITY : capacity;
    }

    /** Appends one line, evicting the oldest when the ring is full. */
    public void append(String line) {
        if (line == null || line.isEmpty()) {
            return;
        }
        synchronized (lock) {
            lines.addLast(line);
            while (lines.size() > capacity) {
                lines.removeFirst();
                dropped++;
            }
        }
        for (Registration registration : observers) {
            registration.deliver(line);
        }
    }

    public List<String> snapshot(int maxLines) {
        synchronized (lock) {
            return tail(maxLines);
        }
    }

    public String text(int maxLines) {
        List<String> tail = snapshot(maxLines);
        StringBuilder out = new StringBuilder(tail.size() * 48);
        for (String line : tail) {
            out.append(line).append('\n');
        }
        return out.toString();
    }

    public int size() {
        synchronized (lock) {
            return lines.size();
        }
    }

    /** Lines evicted by the ring since the last {@link #clear()}. */
    public long dropped() {
        synchronized (lock) {
            return dropped;
        }
    }

    /**
     * Empties the buffer and resets every subscriber, so a "clear" in the Debug tab empties the
     * visible log immediately instead of only affecting future reads.
     */
    public void clear() {
        synchronized (lock) {
            lines.clear();
            dropped = 0;
        }
        List<String> empty = new ArrayList<>(0);
        for (Registration registration : observers) {
            registration.deliverSnapshot(empty);
        }
    }

    /**
     * Delivers the backlog, then every new line, until the returned handle is closed.
     *
     * <p>Registration and backlog capture happen under the same lock, so no line can be lost or
     * delivered twice at the hand-off: lines that arrive while the backlog is being flushed are
     * queued and follow it in order.
     */
    public Handle observe(Observer observer) {
        if (observer == null) {
            return new HandleImpl(null);
        }
        Registration registration = new Registration(observer);
        List<String> backlog;
        synchronized (lock) {
            backlog = tail(Integer.MAX_VALUE);
            observers.add(registration);
        }
        registration.flush(backlog);
        return new HandleImpl(registration);
    }

    /** Must be called with {@link #lock} held. */
    private List<String> tail(int maxLines) {
        int limit = maxLines <= 0 ? capacity : maxLines;
        int from = Math.max(0, lines.size() - limit);
        List<String> out = new ArrayList<>(Math.min(limit, lines.size()));
        int index = 0;
        for (String line : lines) {
            if (index++ >= from) {
                out.add(line);
            }
        }
        return out;
    }

    /**
     * One subscriber plus the hand-off state. Until the backlog is flushed, live lines are parked
     * here; afterwards they are delivered directly.
     */
    private static final class Registration {
        private final Observer target;
        private final List<String> pending = new ArrayList<>();
        private boolean ready;

        Registration(Observer target) {
            this.target = target;
        }

        void deliver(String line) {
            synchronized (this) {
                if (!ready) {
                    pending.add(line);
                    return;
                }
            }
            line(line);
        }

        void deliverSnapshot(List<String> snapshot) {
            synchronized (this) {
                if (!ready) {
                    // The backlog being flushed will be superseded by this reset.
                    pending.clear();
                }
            }
            snapshot(snapshot);
        }

        void flush(List<String> backlog) {
            // Delivering under the same monitor that `deliver` takes keeps the order strict:
            // anything arriving concurrently waits here and then follows the backlog.
            synchronized (this) {
                snapshot(backlog);
                for (String line : pending) {
                    line(line);
                }
                pending.clear();
                ready = true;
            }
        }

        private void snapshot(List<String> snapshot) {
            try {
                target.onSnapshot(snapshot);
            } catch (Throwable ignored) {
                // A broken observer must never break logging.
            }
        }

        private void line(String line) {
            try {
                target.onLine(line);
            } catch (Throwable ignored) {
                // A broken observer must never break logging.
            }
        }
    }

    private final class HandleImpl implements Handle {
        private final Registration registration;

        HandleImpl(Registration registration) {
            this.registration = registration;
        }

        @Override
        public void close() {
            if (registration != null) {
                observers.remove(registration);
            }
        }
    }
}
