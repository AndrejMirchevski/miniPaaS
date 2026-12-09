package dev.minipaas.backend.build.pipeline;

import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.context;
import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.props;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.ConnectException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import io.fabric8.kubernetes.client.KubernetesClientException;

import org.junit.jupiter.api.Test;

import dev.minipaas.backend.build.BuildStep;
import dev.minipaas.backend.k8s.DeploymentFailedException;
import dev.minipaas.backend.k8s.KubeDeployer;
import dev.minipaas.backend.k8s.RouteCheck;

class KubeDeployStepTest {

    final Path tmp = Path.of("/tmp/unused");
    final List<String> log = new ArrayList<>();
    final KubeDeployer deployer = mock(KubeDeployer.class);
    final RouteCheck routes = mock(RouteCheck.class);
    final KubeDeployStep step = new KubeDeployStep(deployer, routes, props(tmp, tmp, tmp));

    private BuildContext ctx() {
        BuildContext ctx = context(7, "demo", "file:///x", ".", tmp, log);
        ctx.setImage("localhost:5000/demo:b7");
        return ctx;
    }

    @Test
    void deploysThePushedImageAndPrintsTheUrl() throws Exception {
        when(routes.waitUntilRouted(eq("http://demo.localhost"), any(), any())).thenReturn(true);
        step.execute(ctx());

        verify(deployer).deploy(eq("demo"), eq("localhost:5000/demo:b7"), eq(8080), eq(7L), any());
        assertThat(log).contains("[minipaas] Live at http://demo.localhost");
    }

    @Test
    void missingRouteIsOnlyAWarning() throws Exception {
        when(routes.waitUntilRouted(any(), any(), any())).thenReturn(false);
        step.execute(ctx());

        assertThat(log).anyMatch(l -> l.startsWith("[minipaas] Deployed, but http://demo.localhost is not routed"));
    }

    @Test
    void failedRolloutBecomesAStepFailureWithTheSameMessage() throws Exception {
        doThrow(new DeploymentFailedException("'demo' did not become ready: CrashLoopBackOff"))
                .when(deployer).deploy(anyString(), anyString(), anyInt(), anyLong(), any());

        assertThatThrownBy(() -> step.execute(ctx()))
                .isInstanceOf(StepFailedException.class)
                .hasMessage("'demo' did not become ready: CrashLoopBackOff")
                .satisfies(e -> assertThat(((StepFailedException) e).step()).isEqualTo(BuildStep.DEPLOY));
    }

    @Test
    void unreachableApiServerNamesK3s() throws Exception {
        doThrow(new KubernetesClientException("Operation: [get] failed", new ConnectException("Connection refused")))
                .when(deployer).deploy(anyString(), anyString(), anyInt(), anyLong(), any());

        assertThatThrownBy(() -> step.execute(ctx()))
                .isInstanceOf(StepFailedException.class)
                .hasMessageContaining("Connection refused")
                .hasMessageContaining("is k3s running?");
    }

    @Test
    void refusesToRunWithoutAnImage() {
        assertThatThrownBy(() -> step.execute(context(8, "demo", "file:///x", ".", tmp, log)))
                .isInstanceOf(StepFailedException.class).hasMessage("no image to deploy");
        verifyNoInteractions(deployer);
    }
}
