package dev.minipaas.backend.build.log;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import dev.minipaas.backend.config.MinipaasProperties;

/**
 * Owns all build logs: live ones in memory, finished ones as files in
 * {@code <dataDir>/builds/<buildId>.log}.
 */
@Component
public class BuildLogHub {

    private final Path dir;
    private final long maxBytes;
    /** Guarded by {@code this}; so open/close and the live-or-file decision in subscribe are atomic. */
    private final Map<Long, BuildLog> live = new HashMap<>();

    @Autowired // the package-private constructor below is for tests
    public BuildLogHub(MinipaasProperties props) {
        this(props.buildLogDir(), BuildLog.DEFAULT_MAX_BYTES);
    }

    BuildLogHub(Path dir, long maxBytes) {
        this.dir = dir;
        this.maxBytes = maxBytes;
    }

    /** Starts a new, empty log for a build (overwrites a leftover file with the same id). */
    public synchronized BuildLog open(long buildId) {
        if (live.containsKey(buildId)) {
            throw new IllegalStateException("log of build " + buildId + " is already open");
        }
        try {
            BuildLog log = new BuildLog(buildId, fileFor(buildId), maxBytes);
            live.put(buildId, log);
            return log;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot create log for build " + buildId, e);
        }
    }

    /** Finishes a build's log: listeners get {@code onClose}; later subscribers replay the file. */
    public synchronized void close(long buildId) {
        BuildLog log = live.remove(buildId);
        if (log != null) {
            log.close();
        }
    }

    /**
     * Replays a build's log to the listener and, if the build is still running, keeps it subscribed.
     *
     * @throws NoSuchBuildLogException if the build has no log (not started yet, or unknown)
     */
    public void subscribe(long buildId, BuildLogListener listener) {
        BuildLog running;
        synchronized (this) {
            running = live.get(buildId);
            if (running == null && !Files.isRegularFile(fileFor(buildId))) {
                throw new NoSuchBuildLogException(buildId);
            }
        }
        if (running != null) {
            running.subscribe(listener); // closed meanwhile? BuildLog then replays + onClose itself
            return;
        }
        // finished build: the file is complete and never changes again
        try {
            for (String line : Files.readAllLines(fileFor(buildId), StandardCharsets.UTF_8)) {
                listener.onLine(line);
            }
            listener.onClose();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read log of build " + buildId, e);
        }
    }

    public void unsubscribe(long buildId, BuildLogListener listener) {
        BuildLog running;
        synchronized (this) {
            running = live.get(buildId);
        }
        if (running != null) {
            running.unsubscribe(listener);
        }
    }

    public synchronized boolean isLive(long buildId) {
        return live.containsKey(buildId);
    }

    /** All lines of a build's log so far (for tests and plain-text download). */
    public List<String> lines(long buildId) {
        try {
            Path f = fileFor(buildId);
            if (!Files.isRegularFile(f)) {
                throw new NoSuchBuildLogException(buildId);
            }
            return Files.readAllLines(f, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    Path fileFor(long buildId) {
        return dir.resolve(buildId + ".log");
    }
}
