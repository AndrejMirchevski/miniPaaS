package dev.minipaas.backend.k8s;

import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentCondition;
import io.fabric8.kubernetes.api.model.apps.DeploymentSpec;
import io.fabric8.kubernetes.api.model.apps.DeploymentStatus;

/**
 * Where a Deployment's rollout stands, with the same rules as {@code kubectl rollout status}.
 *
 * <p>The {@code observedGeneration} check matters: right after an update the status still
 * describes the old generation, which already looks finished ("1 updated, 1 ready").
 */
public record RolloutStatus(State state, String message) {

    public enum State { WAITING, COMPLETE, FAILED }

    public boolean complete() {
        return state == State.COMPLETE;
    }

    public boolean failed() {
        return state == State.FAILED;
    }

    public static RolloutStatus of(Deployment d) {
        Long generation = d.getMetadata() == null ? null : d.getMetadata().getGeneration();
        DeploymentStatus status = d.getStatus();
        if (status == null || status.getObservedGeneration() == null || generation == null
                || status.getObservedGeneration() < generation) {
            return waiting("waiting for the deployment update to be observed");
        }
        if (status.getConditions() != null) {
            for (DeploymentCondition c : status.getConditions()) {
                if ("Progressing".equals(c.getType()) && "ProgressDeadlineExceeded".equals(c.getReason())) {
                    return new RolloutStatus(State.FAILED, "rollout exceeded its progress deadline");
                }
            }
        }
        DeploymentSpec spec = d.getSpec();
        int desired = spec == null || spec.getReplicas() == null ? 1 : spec.getReplicas();
        int updated = n(status.getUpdatedReplicas());
        int total = n(status.getReplicas());
        int available = n(status.getAvailableReplicas());
        if (updated < desired) {
            return waiting(updated + " of " + desired + " new pod(s) created");
        }
        if (total > updated) {
            return waiting((total - updated) + " old pod(s) still terminating");
        }
        if (available < updated) {
            return waiting(available + " of " + updated + " new pod(s) ready");
        }
        return new RolloutStatus(State.COMPLETE, updated + " of " + desired + " pod(s) ready");
    }

    private static RolloutStatus waiting(String message) {
        return new RolloutStatus(State.WAITING, message);
    }

    private static int n(Integer value) {
        return value == null ? 0 : value;
    }
}
