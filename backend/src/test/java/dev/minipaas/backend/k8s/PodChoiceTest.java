package dev.minipaas.backend.k8s;

import static dev.minipaas.backend.k8s.RuntimeStatusEvaluateTest.pod;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import io.fabric8.kubernetes.api.model.Pod;

import org.junit.jupiter.api.Test;

class PodChoiceTest {

    final Pod oldReady = pod("old-ready", "2026-12-09T09:00:00Z", "Running", true, 0, null);
    final Pod newStarting = pod("new-starting", "2026-12-09T10:00:00Z", "Running", false, 0, null);
    final Pod newCrashing = pod("new-crashing", "2026-12-09T10:00:00Z", "Running", false, 2, "CrashLoopBackOff");

    private static String choose(List<Pod> pods, boolean preferCrashed) {
        Pod p = PodLogService.choose(pods, preferCrashed);
        return p == null ? null : p.getMetadata().getName();
    }

    @Test
    void readyPodWinsOverANewerOneThatIsNotReady() {
        assertThat(choose(List.of(newStarting, oldReady), false)).isEqualTo("old-ready");
    }

    @Test
    void newestPodWhenNoneIsReady() {
        Pod older = pod("older", "2026-12-09T08:00:00Z", "Running", false, 0, null);
        assertThat(choose(List.of(older, newStarting), false)).isEqualTo("new-starting");
    }

    @Test
    void previousLogPrefersACrashedPod() {
        assertThat(choose(List.of(oldReady, newCrashing), true)).isEqualTo("new-crashing");
        assertThat(choose(List.of(oldReady, newCrashing), false)).isEqualTo("old-ready");
    }

    @Test
    void podsShuttingDownComeLast() {
        Pod stopping = pod("stopping", "2026-12-09T09:00:00Z", "Running", true, 0, null);
        stopping.getMetadata().setDeletionTimestamp("2026-12-09T10:00:05Z");
        assertThat(choose(List.of(stopping, newStarting), false)).isEqualTo("new-starting");
        assertThat(choose(List.of(stopping), false)).isEqualTo("stopping");
    }

    @Test
    void noPods() {
        assertThat(choose(List.of(), false)).isNull();
    }
}
