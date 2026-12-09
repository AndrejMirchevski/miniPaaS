package dev.minipaas.backend.build.log;

import java.io.BufferedWriter;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The log of one running build: every line is appended to a file and pushed to live listeners.
 * <p>
 * {@link #subscribe} replays the file and registers the listener under the same lock that
 * {@link #append} uses, so a listener sees every line exactly once, in order, no matter when
 * it subscribes. Created and closed by {@link BuildLogHub}.
 */
public class BuildLog {

    private static final Logger log = LoggerFactory.getLogger(BuildLog.class);

    /** Default size cap, so a runaway build can't fill the disk. */
    static final long DEFAULT_MAX_BYTES = 20L * 1024 * 1024;
    static final String TRUNCATED_MARKER = "[minipaas] log truncated: more than %d MB of output";

    private final long buildId;
    private final Path file;
    private final long maxBytes;
    private final List<BuildLogListener> listeners = new ArrayList<>();

    private BufferedWriter writer;
    private long bytes;
    private boolean truncated;
    private boolean closed;

    BuildLog(long buildId, Path file, long maxBytes) throws IOException {
        this.buildId = buildId;
        this.file = file;
        this.maxBytes = maxBytes;
        Files.createDirectories(file.getParent());
        // FileOutputStream, not Files.newBufferedWriter: a channel-based stream is closed for good
        // when the writing thread is interrupted, and cancelling a build interrupts the worker
        this.writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file.toFile()),
                StandardCharsets.UTF_8));
    }

    public long buildId() {
        return buildId;
    }

    /** Appends one line (without line terminator). Ignored after {@link #close()} or once truncated. */
    public synchronized void append(String line) {
        if (closed || truncated) {
            return;
        }
        bytes += line.getBytes(StandardCharsets.UTF_8).length + 1;
        if (bytes > maxBytes) {
            truncated = true;
            line = TRUNCATED_MARKER.formatted(maxBytes / (1024 * 1024));
        }
        write(line);
        for (BuildLogListener listener : List.copyOf(listeners)) {
            try {
                listener.onLine(line);
            } catch (RuntimeException e) {
                listeners.remove(listener);
                log.debug("build {}: listener removed after error: {}", buildId, e.toString());
            }
        }
    }

    /** Replays all lines so far, then follows live lines; gets {@code onClose} immediately if already closed. */
    public synchronized void subscribe(BuildLogListener listener) {
        try {
            flush();
            try (Stream<String> lines = Files.lines(file, StandardCharsets.UTF_8)) {
                lines.forEach(listener::onLine);
            }
            if (closed) {
                listener.onClose();
            } else {
                listeners.add(listener);
            }
        } catch (IOException | RuntimeException e) {
            log.debug("build {}: subscribe failed: {}", buildId, e.toString());
        }
    }

    public synchronized void unsubscribe(BuildLogListener listener) {
        listeners.remove(listener);
    }

    public synchronized int listenerCount() {
        return listeners.size();
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    /** Ends the log: closes the file and sends {@code onClose} to all listeners. Idempotent. */
    synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException e) {
                log.warn("build {}: could not close log file {}: {}", buildId, file, e.toString());
            }
            writer = null;
        }
        for (BuildLogListener listener : List.copyOf(listeners)) {
            try {
                listener.onClose();
            } catch (RuntimeException e) {
                log.debug("build {}: listener failed on close: {}", buildId, e.toString());
            }
        }
        listeners.clear();
    }

    private void write(String line) {
        if (writer == null) {
            return; // an earlier write failed: keep serving live listeners
        }
        try {
            writer.write(line);
            writer.newLine();
            writer.flush(); // line by line, so a replay from the file is always complete
        } catch (IOException e) {
            log.warn("build {}: writing log file {} failed, continuing without file: {}", buildId, file,
                    e.toString());
            try {
                writer.close();
            } catch (IOException ignored) {
                // already failing
            }
            writer = null;
        }
    }

    private void flush() throws IOException {
        if (writer != null) {
            writer.flush();
        }
    }
}
