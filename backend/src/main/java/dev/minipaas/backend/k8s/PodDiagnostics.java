package dev.minipaas.backend.k8s;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import io.fabric8.kubernetes.api.model.ContainerStateTerminated;
import io.fabric8.kubernetes.api.model.ContainerStateWaiting;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodCondition;

/** Human-readable pod state for build logs and error messages. Pure. */
public final class PodDiagnostics {

    /**
     * Waiting reasons that won't fix themselves within a deploy: the image can't be pulled or
     * the app keeps crashing. Waiting for the full deploy timeout would only delay the error.
     * ErrImagePull is not here: a single failed pull is retried and may succeed.
     */
    static final Set<String> FATAL_REASONS = Set.of("ImagePullBackOff", "InvalidImageName",
            "CrashLoopBackOff", "CreateContainerConfigError", "CreateContainerError", "RunContainerError");

    private PodDiagnostics() {
    }

    /** e.g. {@code pod demo-6f9c-x7k2q: Running, not ready (restarts 0)}. */
    public static String describe(Pod pod) {
        StringBuilder sb = new StringBuilder("pod ").append(pod.getMetadata().getName()).append(": ");
        String phase = pod.getStatus() == null || pod.getStatus().getPhase() == null ? "Pending"
                : pod.getStatus().getPhase();
        sb.append(phase);
        Optional<ContainerStatus> cs = appContainer(pod);
        if (cs.isEmpty()) {
            unschedulable(pod).ifPresent(m -> sb.append(", unschedulable: ").append(m));
            return sb.toString();
        }
        ContainerStatus c = cs.get();
        ContainerStateWaiting waiting = c.getState() == null ? null : c.getState().getWaiting();
        if (waiting != null) {
            sb.append(", ").append(waiting.getReason());
            if (waiting.getMessage() != null && !waiting.getMessage().isBlank()) {
                sb.append(" (").append(oneLine(waiting.getMessage())).append(')');
            }
        } else if (Boolean.TRUE.equals(c.getReady())) {
            sb.append(", ready");
        } else {
            sb.append(", not ready");
        }
        int restarts = c.getRestartCount() == null ? 0 : c.getRestartCount();
        if (restarts > 0) {
            sb.append(", restarts ").append(restarts);
            ContainerStateTerminated last = c.getLastState() == null ? null : c.getLastState().getTerminated();
            if (last != null) {
                sb.append(", last exit code ").append(last.getExitCode());
                if (last.getReason() != null) {
                    sb.append(" (").append(last.getReason()).append(')');
                }
            }
        }
        return sb.toString();
    }

    /** The reason this pod can't become ready, if it is one of {@link #FATAL_REASONS}. */
    public static Optional<String> fatalReason(Pod pod) {
        return appContainer(pod)
                .map(c -> c.getState() == null ? null : c.getState().getWaiting())
                .map(ContainerStateWaiting::getReason)
                .filter(FATAL_REASONS::contains);
    }

    /** True if the app container has crashed at least once (its previous log is worth showing). */
    public static boolean hasCrashed(Pod pod) {
        return appContainer(pod).map(c -> c.getRestartCount() != null && c.getRestartCount() > 0).orElse(false);
    }

    public static String describeAll(List<Pod> pods) {
        if (pods.isEmpty()) {
            return "no pod created yet";
        }
        return String.join("; ", pods.stream().map(PodDiagnostics::describe).toList());
    }

    private static Optional<ContainerStatus> appContainer(Pod pod) {
        if (pod.getStatus() == null || pod.getStatus().getContainerStatuses() == null) {
            return Optional.empty();
        }
        return pod.getStatus().getContainerStatuses().stream()
                .filter(c -> KubeManifests.CONTAINER.equals(c.getName()))
                .findFirst();
    }

    private static Optional<String> unschedulable(Pod pod) {
        if (pod.getStatus() == null || pod.getStatus().getConditions() == null) {
            return Optional.empty();
        }
        return pod.getStatus().getConditions().stream()
                .filter(c -> "PodScheduled".equals(c.getType()) && "False".equals(c.getStatus()))
                .map(PodCondition::getMessage)
                .filter(m -> m != null && !m.isBlank())
                .map(PodDiagnostics::oneLine)
                .findFirst();
    }

    private static String oneLine(String s) {
        return s.replaceAll("\\s+", " ").trim();
    }
}
