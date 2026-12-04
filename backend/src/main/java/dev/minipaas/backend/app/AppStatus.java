package dev.minipaas.backend.app;

/**
 * What the dashboard shows for an app. Computed, never stored: from the latest build
 * (stage 5) and the Deployment's readiness on k3s (stage 8).
 */
public enum AppStatus {
    /** Registered, never deployed. */
    NOT_DEPLOYED,
    /** A build is queued or running. */
    BUILDING,
    /** The latest build failed and nothing is running. */
    FAILED,
    /** Deployed, but no pod is ready yet. */
    STARTING,
    /** At least one pod is ready; reachable at its URL. */
    RUNNING,
    /** Deployed before, but no pod is ready (crashed, deleted, ...). */
    DOWN
}
