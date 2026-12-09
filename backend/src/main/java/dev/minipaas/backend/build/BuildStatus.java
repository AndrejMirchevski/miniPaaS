package dev.minipaas.backend.build;

public enum BuildStatus {
    QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED;

    /** Queued or running: the app is busy. */
    public boolean isActive() {
        return this == QUEUED || this == RUNNING;
    }
}
