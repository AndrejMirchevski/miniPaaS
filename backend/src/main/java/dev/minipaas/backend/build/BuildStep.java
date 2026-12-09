package dev.minipaas.backend.build;

/** Phases of a build, in order. Stored on the build so the dashboard can show progress. */
public enum BuildStep {
    /** git clone + locate the app folder and its Dockerfile. */
    CLONE,
    /** Download Maven dependencies into the shared cache (online only). */
    WARM,
    /** docker build. */
    BUILD,
    /** docker push to the local registry. */
    PUSH,
    /** Apply Deployment/Service/Ingress on k3s and wait for the rollout (stage 7). */
    DEPLOY
}
