package dev.minipaas.backend.k8s;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodConditionBuilder;

import org.junit.jupiter.api.Test;

class PodDiagnosticsTest {

    private static PodBuilder pod(String phase) {
        return new PodBuilder().withNewMetadata().withName("demo-abc").endMetadata()
                .withNewStatus().withPhase(phase).endStatus();
    }

    private static Pod waiting(String reason, String message) {
        return pod("Pending").editStatus().addToContainerStatuses(new ContainerStatusBuilder()
                .withName("app").withReady(false).withRestartCount(0)
                .withNewState().withNewWaiting().withReason(reason).withMessage(message).endWaiting().endState()
                .build()).endStatus().build();
    }

    @Test
    void readyAndNotReadyPods() {
        Pod ready = pod("Running").editStatus().addToContainerStatuses(new ContainerStatusBuilder()
                .withName("app").withReady(true).withRestartCount(0)
                .withNewState().withNewRunning().endRunning().endState().build()).endStatus().build();
        Pod notReady = pod("Running").editStatus().addToContainerStatuses(new ContainerStatusBuilder()
                .withName("app").withReady(false).withRestartCount(0)
                .withNewState().withNewRunning().endRunning().endState().build()).endStatus().build();

        assertThat(PodDiagnostics.describe(ready)).isEqualTo("pod demo-abc: Running, ready");
        assertThat(PodDiagnostics.describe(notReady)).isEqualTo("pod demo-abc: Running, not ready");
        assertThat(PodDiagnostics.fatalReason(notReady)).isEmpty();
    }

    @Test
    void crashLoopIsFatalAndShowsTheLastExitCode() {
        Pod crashing = pod("Running").editStatus().addToContainerStatuses(new ContainerStatusBuilder()
                .withName("app").withReady(false).withRestartCount(3)
                .withNewState().withNewWaiting().withReason("CrashLoopBackOff")
                    .withMessage("back-off 40s restarting failed container").endWaiting().endState()
                .withNewLastState().withNewTerminated().withExitCode(1).withReason("Error").endTerminated()
                    .endLastState()
                .build()).endStatus().build();

        assertThat(PodDiagnostics.describe(crashing)).isEqualTo("pod demo-abc: Running, CrashLoopBackOff "
                + "(back-off 40s restarting failed container), restarts 3, last exit code 1 (Error)");
        assertThat(PodDiagnostics.fatalReason(crashing)).contains("CrashLoopBackOff");
        assertThat(PodDiagnostics.hasCrashed(crashing)).isTrue();
    }

    @Test
    void imagePullBackOffIsFatalButASingleFailedPullIsNot() {
        assertThat(PodDiagnostics.fatalReason(waiting("ImagePullBackOff", "Back-off pulling image")))
                .contains("ImagePullBackOff");
        assertThat(PodDiagnostics.fatalReason(waiting("ErrImagePull", "not found"))).isEmpty();
        assertThat(PodDiagnostics.fatalReason(waiting("ContainerCreating", null))).isEmpty();
        assertThat(PodDiagnostics.describe(waiting("ContainerCreating", null)))
                .isEqualTo("pod demo-abc: Pending, ContainerCreating");
    }

    @Test
    void multiLineMessagesAreFlattened() {
        assertThat(PodDiagnostics.describe(waiting("ErrImagePull", "failed\n  to pull")))
                .isEqualTo("pod demo-abc: Pending, ErrImagePull (failed to pull)");
    }

    @Test
    void unscheduledPodShowsTheSchedulerMessage() {
        Pod p = pod("Pending").editStatus().addToConditions(new PodConditionBuilder().withType("PodScheduled")
                .withStatus("False").withReason("Unschedulable").withMessage("0/1 nodes are available").build())
                .endStatus().build();
        assertThat(PodDiagnostics.describe(p)).isEqualTo("pod demo-abc: Pending, unschedulable: 0/1 nodes are available");
    }

    @Test
    void noPods() {
        assertThat(PodDiagnostics.describeAll(List.of())).isEqualTo("no pod created yet");
    }
}
