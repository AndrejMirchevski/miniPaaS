package dev.minipaas.backend.k8s;

/** What k3s says about an app, before it's merged with the build history. */
public enum RuntimeState {
    /** No Deployment. */
    NOT_DEPLOYED,
    /** Deployment exists, no pod ready yet, and nothing has gone wrong so far. */
    STARTING,
    /** At least one pod is ready. */
    RUNNING,
    /** No pod ready and one can't start: crash loop, image pull error, scaled to 0, ... */
    DOWN,
    /** The Kubernetes API couldn't be asked (k3s stopped?). */
    UNREACHABLE
}
