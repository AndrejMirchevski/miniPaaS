package dev.minipaas.backend.k8s;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.networking.v1.Ingress;
import io.fabric8.kubernetes.api.model.networking.v1.IngressRule;

import org.junit.jupiter.api.Test;

import dev.minipaas.backend.config.MinipaasProperties;

class KubeManifestsTest {

    static MinipaasProperties props(String namespace) {
        Path p = Path.of("/tmp/x");
        return new MinipaasProperties(p, p, p, "localhost:5000", namespace, "localhost",
                "maven:3-eclipse-temurin-21", Duration.ofMinutes(10), Duration.ofMinutes(3), Duration.ofSeconds(15));
    }

    final KubeManifests m = new KubeManifests(props("minipaas"));

    @Test
    void deploymentRunsTheBuildImageWithATcpReadinessProbe() {
        Deployment d = m.deployment("demo", "localhost:5000/demo:b42", 8080, 42);

        assertThat(d.getApiVersion()).isEqualTo("apps/v1");
        assertThat(d.getKind()).isEqualTo("Deployment");
        assertThat(d.getMetadata().getName()).isEqualTo("demo");
        assertThat(d.getMetadata().getNamespace()).isEqualTo("minipaas");
        assertThat(d.getMetadata().getLabels()).containsEntry("app.kubernetes.io/managed-by", "minipaas")
                .containsEntry("minipaas.dev/app", "demo")
                .doesNotContainKey("minipaas.dev/build");
        assertThat(d.getSpec().getReplicas()).isEqualTo(1);
        // the selector must never change between deploys (it is immutable): no build id in it
        assertThat(d.getSpec().getSelector().getMatchLabels()).containsExactlyEntriesOf(
                Map.of("minipaas.dev/app", "demo"));
        assertThat(d.getSpec().getTemplate().getMetadata().getLabels())
                .containsEntry("minipaas.dev/app", "demo").containsEntry("minipaas.dev/build", "42");

        Container c = d.getSpec().getTemplate().getSpec().getContainers().getFirst();
        assertThat(c.getName()).isEqualTo("app");
        assertThat(c.getImage()).isEqualTo("localhost:5000/demo:b42");
        assertThat(c.getImagePullPolicy()).isEqualTo("IfNotPresent");
        assertThat(c.getPorts()).singleElement().satisfies(p -> assertThat(p.getContainerPort()).isEqualTo(8080));
        assertThat(c.getReadinessProbe().getTcpSocket().getPort().getIntVal()).isEqualTo(8080);
        assertThat(c.getReadinessProbe().getHttpGet()).isNull();
        // old pod keeps serving until Traefik has dropped it (no 502s during a rolling update)
        assertThat(c.getLifecycle().getPreStop().getSleep().getSeconds()).isEqualTo(5L);
        assertThat(c.getLifecycle().getPreStop().getExec()).isNull();
    }

    @Test
    void serviceMapsPort80ToTheAppPort() {
        Service s = m.service("demo", 3000);

        assertThat(s.getMetadata().getNamespace()).isEqualTo("minipaas");
        assertThat(s.getSpec().getSelector()).containsExactlyEntriesOf(Map.of("minipaas.dev/app", "demo"));
        assertThat(s.getSpec().getPorts()).singleElement().satisfies(p -> {
            assertThat(p.getPort()).isEqualTo(80);
            assertThat(p.getTargetPort().getIntVal()).isEqualTo(3000);
        });
    }

    @Test
    void ingressRoutesTheAppHostThroughTraefik() {
        Ingress i = m.ingress("demo");

        assertThat(i.getSpec().getIngressClassName()).isEqualTo("traefik");
        IngressRule rule = i.getSpec().getRules().getFirst();
        assertThat(rule.getHost()).isEqualTo("demo.localhost");
        assertThat(rule.getHttp().getPaths()).singleElement().satisfies(p -> {
            assertThat(p.getPath()).isEqualTo("/");
            assertThat(p.getPathType()).isEqualTo("Prefix");
            assertThat(p.getBackend().getService().getName()).isEqualTo("demo");
            assertThat(p.getBackend().getService().getPort().getNumber()).isEqualTo(80);
        });
    }

    @Test
    void namespaceIsLabelledAsManagedByMinipaas() {
        assertThat(new KubeManifests(props("other")).namespaceObject().getMetadata())
                .satisfies(md -> {
                    assertThat(md.getName()).isEqualTo("other");
                    assertThat(md.getLabels()).containsEntry("app.kubernetes.io/managed-by", "minipaas");
                });
    }
}
