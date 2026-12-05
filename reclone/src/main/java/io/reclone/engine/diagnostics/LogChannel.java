package io.reclone.engine.diagnostics;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.Charset;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The small loopback server that lets guest processes log into the host's {@link LogStore}.
 *
 * <p>Android's abstract-namespace {@code LocalSocket} is used deliberately:
 *
 * <ul>
 *   <li>no {@code INTERNET} permission — a TCP {@code ServerSocket} would require adding that
 *       permission to the manifest, which is a real surface change for a sandboxing app;
 *   <li>no file on disk — a Unix socket path would be a file, and the whole point is to keep the
 *       log in memory;
 *   <li>no cleanup — the abstract name disappears with the last open descriptor, so a crashed
 *       guest can never leave a stale endpoint behind;
 *   <li>the name carries the UID, so two ReClone installs on one device cannot collide.
 * </ul>
 *
 * <p>The protocol is one line per line, UTF-8, no framing headers: the log is text and stays text.
 * The server side never blocks the writer (each client gets its own reader thread) and the client
 * side never blocks the caller (a bounded queue feeds a single writer thread).
 */
public final class LogChannel {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int CLIENT_QUEUE = 8192;
    private static final int FLUSH_EVERY = 32;
    private static final long RETRY_DELAY_MS = 200L;

    private LogChannel() {
    }

    /** Abstract socket name for this install; the UID keeps devices with two installs apart. */
    public static String name(int uid) {
        return "reclone.diagnostics." + uid;
    }

    /** Host side: accepts guest connections and feeds every line into the store. */
    public static final class Server {
        private volatile LocalServerSocket server;
        private volatile boolean running;

        public boolean start(String name, final LogStore store) {
            if (name == null || store == null || running) {
                return false;
            }
            try {
                server = new LocalServerSocket(name);
            } catch (Throwable error) {
                // Not an Android runtime (unit tests), or the name is taken by another install.
                // Diagnostics still work locally; only guest lines are missing.
                server = null;
                return false;
            }
            running = true;
            Thread acceptor = new Thread(new Runnable() {
                @Override
                public void run() {
                    acceptLoop(store);
                }
            }, "reclone-log-accept");
            acceptor.setDaemon(true);
            acceptor.start();
            return true;
        }

        public boolean isRunning() {
            return running;
        }

        public void stop() {
            running = false;
            LocalServerSocket socket = server;
            server = null;
            closeQuietly(socket);
        }

        private void acceptLoop(LogStore store) {
            while (running) {
                LocalSocket client;
                try {
                    client = server.accept();
                } catch (Throwable error) {
                    if (!running) {
                        return;
                    }
                    // A failed accept must not spin: the server socket may be closing.
                    sleep(RETRY_DELAY_MS);
                    continue;
                }
                if (client == null) {
                    continue;
                }
                Thread reader = new Thread(reader(client, store), "reclone-log-reader");
                reader.setDaemon(true);
                reader.start();
            }
        }

        private Runnable reader(final LocalSocket client, final LogStore store) {
            return new Runnable() {
                @Override
                public void run() {
                    BufferedReader input = null;
                    try {
                        input = new BufferedReader(
                                new InputStreamReader(client.getInputStream(), UTF8));
                        String line;
                        while ((line = input.readLine()) != null) {
                            store.append(line);
                        }
                    } catch (Throwable ignored) {
                        // The guest process died or closed the socket; its lines simply stop.
                    } finally {
                        closeQuietly(input);
                        closeQuietly(client);
                    }
                }
            };
        }
    }

    /** Guest side: queues lines and streams them to the host, reconnecting as needed. */
    public static final class Client {
        private final BlockingQueue<String> queue = new ArrayBlockingQueue<>(CLIENT_QUEUE);
        private final AtomicLong dropped = new AtomicLong();
        private volatile boolean running;
        private volatile LocalSocket socket;
        private volatile Writer writer;
        private String name;

        public boolean start(String name) {
            if (name == null || running) {
                return false;
            }
            this.name = name;
            running = true;
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    pump();
                }
            }, "reclone-log-client");
            worker.setDaemon(true);
            worker.start();
            return true;
        }

        /** Never blocks and never throws: logging must not be the reason something fails. */
        public void offer(String line) {
            if (line == null || line.isEmpty()) {
                return;
            }
            if (!queue.offer(line)) {
                dropped.incrementAndGet();
            }
        }

        public boolean isConnected() {
            return writer != null;
        }

        /** Lines lost because the queue was full or the host was unreachable. */
        public long dropped() {
            return dropped.get();
        }

        public void stop() {
            running = false;
            disconnect();
        }

        private void pump() {
            int sinceFlush = 0;
            while (running) {
                String line;
                try {
                    line = queue.poll(250L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (line == null) {
                    flush();
                    sinceFlush = 0;
                    continue;
                }
                Writer out = ensureConnected();
                if (out == null) {
                    dropped.incrementAndGet();
                    continue;
                }
                try {
                    out.write(line);
                    out.write('\n');
                    sinceFlush++;
                    if (sinceFlush >= FLUSH_EVERY || queue.isEmpty()) {
                        out.flush();
                        sinceFlush = 0;
                    }
                } catch (Throwable error) {
                    dropped.incrementAndGet();
                    disconnect();
                }
            }
            disconnect();
        }

        private Writer ensureConnected() {
            Writer current = writer;
            if (current != null) {
                return current;
            }
            if (!running) {
                return null;
            }
            try {
                LocalSocket candidate = new LocalSocket();
                candidate.connect(
                        new LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT));
                socket = candidate;
                Writer created = new OutputStreamWriter(candidate.getOutputStream(), UTF8);
                writer = created;
                return created;
            } catch (Throwable error) {
                disconnect();
                // The host opens the server in Application.attachBaseContext, so this window is
                // short; back off instead of spinning on a failing connect.
                sleep(RETRY_DELAY_MS);
                return null;
            }
        }

        private void flush() {
            Writer out = writer;
            if (out == null) {
                return;
            }
            try {
                out.flush();
            } catch (Throwable error) {
                disconnect();
            }
        }

        private void disconnect() {
            Writer out = writer;
            writer = null;
            closeQuietly(out);
            LocalSocket local = socket;
            socket = null;
            closeQuietly(local);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Throwable ignored) {
            // Nothing useful to do.
        }
    }
}
