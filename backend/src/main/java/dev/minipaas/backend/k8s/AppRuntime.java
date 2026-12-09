package dev.minipaas.backend.k8s;

import java.time.Instant;
import java.util.List;

/**
 * An app's Deployment and pods as k3s sees them.
 *
 * @param image   image of the Deployment's pod template (what k3s runs or tries to run)
 * @param ready   ready pods
 * @param desired replicas asked for
 * @param pods    newest first; includes pods that are shutting down during a rollout
 * @param message why the state is what it is, for people (e.g. "pod demo-x: Running, CrashLoopBackOff")
 */
public record AppRuntime(RuntimeState state, String image, int ready, int desired, List<PodInfo> pods,
        String message) {

    public static AppRuntime notDeployed() {
        return new AppRuntime(RuntimeState.NOT_DEPLOYED, null, 0, 0, List.of(), null);
    }

    public static AppRuntime unreachable(String message) {
        return new AppRuntime(RuntimeState.UNREACHABLE, null, 0, 0, List.of(), message);
    }

    /**
     * @param build    the MiniPaaS build the pod runs (label {@code minipaas.dev/build}), or null
     * @param reason   why the container isn't running (e.g. CrashLoopBackOff), or null
     * @param stopping the pod is shutting down (replaced by a rollout or being deleted)
     */
    public record PodInfo(String name, Long build, String phase, boolean ready, int restarts, String reason,
            boolean stopping, Instant createdAt) {
    }
}
