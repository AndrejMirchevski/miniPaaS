package dev.minipaas.backend.k8s;

import static org.assertj.core.api.Assertions.assertThat;

import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentConditionBuilder;

import org.junit.jupiter.api.Test;

import dev.minipaas.backend.k8s.RolloutStatus.State;

class RolloutStatusTest {

    private static Deployment deployment(long generation, Long observed, Integer replicas, Integer updated,
            Integer available) {
        return new DeploymentBuilder()
                .withNewMetadata().withName("demo").withGeneration(generation).endMetadata()
                .withNewSpec().withReplicas(1).endSpec()
                .withNewStatus()
                    .withObservedGeneration(observed)
                    .withReplicas(replicas).withUpdatedReplicas(updated).withAvailableReplicas(available)
                .endStatus()
                .build();
    }

    @Test
    void staleStatusOfThePreviousGenerationIsNotComplete() {
        // right after an update: the status still describes generation 1, which looks finished
        RolloutStatus s = RolloutStatus.of(deployment(2, 1L, 1, 1, 1));
        assertThat(s.state()).isEqualTo(State.WAITING);
        assertThat(s.message()).contains("observed");
    }

    @Test
    void noStatusYetIsWaiting() {
        Deployment d = new DeploymentBuilder().withNewMetadata().withGeneration(1L).endMetadata().build();
        assertThat(RolloutStatus.of(d).state()).isEqualTo(State.WAITING);
    }

    @Test
    void waitsForTheNewPodToBeCreated() {
        assertThat(RolloutStatus.of(deployment(2, 2L, 1, 0, 1)).message()).isEqualTo("0 of 1 new pod(s) created");
    }

    @Test
    void waitsForTheOldPodToGo() {
        assertThat(RolloutStatus.of(deployment(2, 2L, 2, 1, 1)).message()).isEqualTo("1 old pod(s) still terminating");
    }

    @Test
    void waitsForTheNewPodToBecomeReady() {
        RolloutStatus s = RolloutStatus.of(deployment(1, 1L, 1, 1, null));
        assertThat(s.state()).isEqualTo(State.WAITING);
        assertThat(s.message()).isEqualTo("0 of 1 new pod(s) ready");
    }

    @Test
    void completeWhenTheObservedGenerationIsUpdatedAndAvailable() {
        RolloutStatus s = RolloutStatus.of(deployment(3, 3L, 1, 1, 1));
        assertThat(s.complete()).isTrue();
        assertThat(s.message()).isEqualTo("1 of 1 pod(s) ready");
    }

    @Test
    void progressDeadlineExceededFails() {
        Deployment d = deployment(1, 1L, 1, 1, 0);
        d.getStatus().getConditions().add(new DeploymentConditionBuilder()
                .withType("Progressing").withStatus("False").withReason("ProgressDeadlineExceeded").build());
        assertThat(RolloutStatus.of(d).failed()).isTrue();
    }
}
