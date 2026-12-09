package dev.minipaas.backend.build;

/** Published when a build is saved as QUEUED; the worker picks it up after the commit. */
public record BuildQueuedEvent(long buildId) {
}
