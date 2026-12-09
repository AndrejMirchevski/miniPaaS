package dev.minipaas.backend.k8s;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;

import org.junit.jupiter.api.Test;

class RuntimeStatusEvaluateTest {

    final KubeManifests manifests = new KubeManifests(KubeManifestsTest.props("minipaas"));

    private Deployment deployment(int replicas, Integer ready) {
        Deployment d = manifests.deployment("demo", "localhost:5000/demo:b3", 8080, 3);
        d.getMetadata().setGeneration(1L);
        d.getSpec().setReplicas(replicas);
        d.setStatus(new io.fabric8.kubernetes.api.model.apps.DeploymentStatusBuilder()
                .withObservedGeneration(1L).withReplicas(1).withUpdatedReplicas(1).withReadyReplicas(ready)
                .withAvailableReplicas(ready).build());
        return d;
    }

    static Pod pod(String name, String created, String phase, boolean ready, int restarts, String waiting) {
        ContainerStatusBuilder c = new ContainerStatusBuilder().withName("app").withReady(ready)
                .withRestartCount(restarts);
        if (waiting != null) {
            c.withNewState().withNewWaiting().withReason(waiting).endWaiting().endState();
        } else {
            c.withNewState().withNewRunning().endRunning().endState();
        }
        return new PodBuilder()
                .withNewMetadata().withName(name).withCreationTimestamp(created)
                    .addToLabels("minipaas.dev/app", "demo").addToLabels("minipaas.dev/build", "3").endMetadata()
                .withNewStatus().withPhase(phase).addToContainerStatuses(c.build()).endStatus()
                .build();
    }

    @Test
    void readyPodMeansRunning() {
        AppRuntime r = RuntimeStatusService.evaluate(deployment(1, 1),
                List.of(pod("demo-a", "2026-12-09T10:00:00Z", "Running", true, 0, null)));
        assertThat(r.state()).isEqualTo(RuntimeState.RUNNING);
        assertThat(r.image()).isEqualTo("localhost:5000/demo:b3");
        assertThat(r.ready()).isEqualTo(1);
        assertThat(r.pods()).singleElement().satisfies(p -> {
            assertThat(p.name()).isEqualTo("demo-a");
            assertThat(p.build()).isEqualTo(3L);
            assertThat(p.ready()).isTrue();
            assertThat(p.stopping()).isFalse();
        });
    }

    @Test
    void podComingUpIsStarting() {
        AppRuntime r = RuntimeStatusService.evaluate(deployment(1, null),
                List.of(pod("demo-a", "2026-12-09T10:00:00Z", "Pending", false, 0, "ContainerCreating")));
        assertThat(r.state()).isEqualTo(RuntimeState.STARTING);
        assertThat(r.message()).contains("ContainerCreating");
    }

    @Test
    void noPodYetIsStarting() {
        assertThat(RuntimeStatusService.evaluate(deployment(1, 0), List.of()).state()).isEqualTo(RuntimeState.STARTING);
    }

    @Test
    void crashLoopIsDown() {
        AppRuntime r = RuntimeStatusService.evaluate(deployment(1, 0),
                List.of(pod("demo-a", "2026-12-09T10:00:00Z", "Running", false, 4, "CrashLoopBackOff")));
        assertThat(r.state()).isEqualTo(RuntimeState.DOWN);
        assertThat(r.message()).contains("CrashLoopBackOff");
        assertThat(r.pods().getFirst().reason()).isEqualTo("CrashLoopBackOff");
        assertThat(r.pods().getFirst().restarts()).isEqualTo(4);
    }

    @Test
    void crashedAndRestartingIsDownEvenBeforeTheBackOff() {
        AppRuntime r = RuntimeStatusService.evaluate(deployment(1, 0),
                List.of(pod("demo-a", "2026-12-09T10:00:00Z", "Running", false, 1, null)));
        assertThat(r.state()).isEqualTo(RuntimeState.DOWN);
    }

    @Test
    void scaledToZeroIsDown() {
        AppRuntime r = RuntimeStatusService.evaluate(deployment(0, 0), List.of());
        assertThat(r.state()).isEqualTo(RuntimeState.DOWN);
        assertThat(r.message()).isEqualTo("scaled to 0 replicas");
    }

    @Test
    void oldCrashedPodShuttingDownDoesNotMakeTheAppDown() {
        Pod old = pod("demo-old", "2026-12-09T09:00:00Z", "Running", false, 5, "CrashLoopBackOff");
        old.getMetadata().setDeletionTimestamp("2026-12-09T10:00:05Z");
        AppRuntime r = RuntimeStatusService.evaluate(deployment(1, 0),
                List.of(old, pod("demo-new", "2026-12-09T10:00:00Z", "Pending", false, 0, "ContainerCreating")));
        assertThat(r.state()).isEqualTo(RuntimeState.STARTING);
        assertThat(r.pods()).extracting(AppRuntime.PodInfo::name).containsExactly("demo-new", "demo-old");
        assertThat(r.pods().get(1).stopping()).isTrue();
    }
}
