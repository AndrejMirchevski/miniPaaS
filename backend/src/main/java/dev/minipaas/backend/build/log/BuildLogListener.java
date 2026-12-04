package dev.minipaas.backend.build.log;

/**
 * Receives the lines of one build log. Called while the log's lock is held, so
 * implementations must be fast and must not block (e.g. hand lines to a queue).
 * Throwing from a method unsubscribes the listener.
 */
public interface BuildLogListener {

    void onLine(String line);

    /** The build finished; no more lines will come. */
    void onClose();
}
