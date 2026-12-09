package dev.minipaas.backend.app;

/**
 * What the dashboard shows for an app. Computed, never stored: from the latest build and the
 * Deployment's readiness on k3s (see {@link AppService#status}).
 */
public enum AppStatus {
    /** Registered, never deployed. */
    NOT_DEPLOYED,
    /** A build is queued or running. */
    BUILDING,
    /** The latest build failed and no pod is ready (a previous version that still runs wins: RUNNING). */
    FAILED,
    /** Deployed, but no pod is ready yet. */
    STARTING,
    /** At least one pod is ready; reachable at its URL. */
    RUNNING,
    /** Deployed, but no pod is ready and none can start (crash loop, image missing, ...). */
    DOWN,
    /** k3s can't be reached, so whether the app runs is unknown. */
    UNKNOWN
}
