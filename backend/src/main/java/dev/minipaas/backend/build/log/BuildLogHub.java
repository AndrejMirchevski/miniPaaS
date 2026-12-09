package dev.minipaas.backend.build.log;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import dev.minipaas.backend.config.MinipaasProperties;

/**
 * Owns all build logs: live ones in memory, finished ones as files in
 * {@code <dataDir>/builds/<buildId>.log}.
 */
@Component
public class BuildLogHub {

    private static final Logger log = LoggerFactory.getLogger(BuildLogHub.class);

    private final Path dir;
    private final long maxBytes;
    /** Guarded by {@code this}; so open/close and the live-or-file decision in subscribe are atomic. */
    private final Map<Long, BuildLog> live = new HashMap<>();
    /** Guarded by {@code this}: listeners waiting for a queued build's log to open. */
    private final Map<Long, List<BuildLogListener>> pending = new HashMap<>();
    /** Guarded by {@code this}: builds whose log this process opened and closed. */
    private final Set<Long> closedHere = new HashSet<>();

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
            List<BuildLogListener> waiting = pending.remove(buildId);
            if (waiting != null) {
                waiting.forEach(log::subscribe); // still under the hub lock: no line can slip past
            }
            return log;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot create log for build " + buildId, e);
        }
    }

    /**
     * Finishes a build's log: listeners get {@code onClose}; later subscribers replay the file.
     * Also ends listeners still waiting for a build that never started (e.g. cancelled while queued).
     */
    public synchronized void close(long buildId) {
        BuildLog log = live.remove(buildId);
        if (log != null) {
            log.close();
        }
        closedHere.add(buildId);
        List<BuildLogListener> waiting = pending.remove(buildId);
        if (waiting != null) {
            for (BuildLogListener l : waiting) {
                try {
                    l.onClose();
                } catch (RuntimeException ignored) {
                    // a disconnected client
                }
            }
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
        replayFinished(buildId, listener);
    }

    /**
     * Subscribes to any existing build, using facts instead of guessing from files:
     * <ul>
     * <li>log open → replay + follow live;</li>
     * <li>build finished (per the caller's DB read) or closed by this process → replay the file
     * (no file: just {@code onClose});</li>
     * <li>otherwise (queued, or running but the log isn't open yet) → wait; attached when the
     * log opens, {@code onClose} if the build is closed without ever starting. A leftover file
     * with the same id (e.g. from a reset database) is ignored; opening the log overwrites it.</li>
     * </ul>
     *
     * @param finished true if the build was SUCCEEDED/FAILED/CANCELLED when it was read from the DB
     */
    public void subscribeOrAwait(long buildId, boolean finished, BuildLogListener listener) {
        BuildLog running;
        synchronized (this) {
            running = live.get(buildId);
            if (running == null && !finished && !closedHere.contains(buildId)) {
                pending.computeIfAbsent(buildId, id -> new ArrayList<>()).add(listener);
                return;
            }
        }
        if (running != null) {
            running.subscribe(listener);
        } else if (Files.isRegularFile(fileFor(buildId))) {
            replayFinished(buildId, listener);
        } else {
            listener.onClose(); // finished without a log, e.g. cancelled while queued
        }
    }

    /** A finished build: the file is complete and never changes again. */
    private void replayFinished(long buildId, BuildLogListener listener) {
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
            List<BuildLogListener> waiting = pending.get(buildId);
            if (waiting != null) {
                waiting.remove(listener);
                if (waiting.isEmpty()) {
                    pending.remove(buildId);
                }
            }
        }
        if (running != null) {
            running.unsubscribe(listener);
        }
    }

    /** Live and waiting listeners of a build (for monitoring and tests). */
    public int subscriberCount(long buildId) {
        BuildLog running;
        int waiting;
        synchronized (this) {
            running = live.get(buildId);
            waiting = pending.getOrDefault(buildId, List.of()).size();
        }
        return waiting + (running == null ? 0 : running.listenerCount());
    }

    public synchronized boolean isLive(long buildId) {
        return live.containsKey(buildId);
    }

    /**
     * Deletes the log files of finished builds (their app is being deleted). A build whose log is
     * still open is skipped. Returns how many files were deleted; failures are only logged.
     */
    public int delete(List<Long> buildIds) {
        int deleted = 0;
        for (long id : buildIds) {
            synchronized (this) {
                if (live.containsKey(id)) {
                    continue;
                }
                closedHere.remove(id);
            }
            try {
                if (Files.deleteIfExists(fileFor(id))) {
                    deleted++;
                }
            } catch (IOException e) {
                log.warn("could not delete the log of build {}: {}", id, e.toString());
            }
        }
        return deleted;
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
