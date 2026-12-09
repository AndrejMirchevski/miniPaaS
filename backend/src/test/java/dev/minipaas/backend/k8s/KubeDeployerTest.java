package dev.minipaas.backend.k8s;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import dev.minipaas.backend.process.Command;
import dev.minipaas.backend.process.ProcessRunner;

/**
 * Real deploys on k3s, in the throwaway namespace {@code minipaas-it} (deleted afterwards).
 * Needs k3s (~/.kube/config), Traefik on port 80 and the registry image
 * {@code localhost:5000/test:v1} (nginx, port 80; see SETUP.md). The crash test also needs Docker.
 * Run with: mvn verify -Dtest.excludedGroups= -Dgroups=k8s
 */
@Tag("k8s")
@Timeout(300)
class KubeDeployerTest {

    static final String NAMESPACE = "minipaas-it";
    static final String NGINX = "localhost:5000/test:v1";
    static KubernetesClient client;
    static KubeManifests manifests;

    final List<String> log = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void connect() {
        client = new KubernetesClientBuilder().build();
        assertThat(client.nodes().list().getItems()).as("k3s node").isNotEmpty();
        manifests = new KubeManifests(KubeManifestsTest.props(NAMESPACE));
        removeNamespace(client, NAMESPACE);
    }

    /**
     * Deletes a leftover test namespace (from an aborted run) and waits until it is gone:
     * objects in a namespace that is still terminating would be reused or refused.
     */
    static void removeNamespace(KubernetesClient client, String namespace) {
        client.namespaces().withName(namespace).delete();
        org.awaitility.Awaitility.await("namespace " + namespace + " deleted")
                .atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofMillis(500))
                .until(() -> client.namespaces().withName(namespace).get() == null);
    }

    @AfterAll
    static void cleanUp() {
        if (client != null) {
            client.namespaces().withName(NAMESPACE).delete();
            client.close();
        }
    }

    private KubeDeployer deployer(Duration timeout) {
        return new KubeDeployer(client, manifests, timeout, Duration.ofMillis(500));
    }

    @Test
    void deploysThenRollsOutANewBuild() throws Exception {
        String app = "k8s-it";
        deployer(Duration.ofSeconds(90)).deploy(app, NGINX, 80, 1, log::add);

        assertThat(httpGet("http://" + app + ".localhost")).contains("MiniPaaS works");

        // second deploy: must wait for the NEW pod (observedGeneration), not return on the old status
        deployer(Duration.ofSeconds(90)).deploy(app, NGINX, 80, 2, log::add);

        Deployment d = client.apps().deployments().inNamespace(NAMESPACE).withName(app).get();
        assertThat(d.getStatus().getObservedGeneration()).isEqualTo(d.getMetadata().getGeneration());
        List<Pod> newPods = client.pods().inNamespace(NAMESPACE)
                .withLabels(KubeManifests.podLabels(app, 2)).list().getItems();
        assertThat(newPods).anySatisfy(p -> assertThat(p.getStatus().getContainerStatuses().getFirst().getReady())
                .isTrue());
        assertThat(d.getSpec().getTemplate().getMetadata().getLabels()).containsEntry("minipaas.dev/build", "2");
        assertThat(log).anyMatch(l -> l.startsWith("Updating Deployment"));
        assertThat(httpGet("http://" + app + ".localhost")).contains("MiniPaaS works");
    }

    @Test
    void cleanerDeletesOnlyTheAppsObjects() throws Exception {
        deployer(Duration.ofSeconds(90)).deploy("k8s-it-del", NGINX, 80, 1, log::add);
        deployer(Duration.ofSeconds(90)).deploy("k8s-it-keep", NGINX, 80, 1, log::add);
        KubeAppCleaner cleaner = new KubeAppCleaner(client, manifests);

        assertThat(cleaner.delete("k8s-it-del"))
                .containsExactlyInAnyOrder("Ingress/k8s-it-del", "Service/k8s-it-del", "Deployment/k8s-it-del");

        assertThat(client.apps().deployments().inNamespace(NAMESPACE).withName("k8s-it-del").get()).isNull();
        assertThat(client.services().inNamespace(NAMESPACE).withName("k8s-it-del").get()).isNull();
        assertThat(client.network().v1().ingresses().inNamespace(NAMESPACE).withName("k8s-it-del").get()).isNull();
        org.awaitility.Awaitility.await("pods of k8s-it-del gone").atMost(Duration.ofSeconds(60))
                .until(() -> client.pods().inNamespace(NAMESPACE).withLabel(KubeManifests.APP_LABEL, "k8s-it-del")
                        .list().getItems().isEmpty());
        assertThat(client.apps().deployments().inNamespace(NAMESPACE).withName("k8s-it-keep").get()).isNotNull();
        assertThat(httpGet("http://k8s-it-keep.localhost")).contains("MiniPaaS works");

        assertThat(cleaner.delete("k8s-it-del")).isEmpty(); // repeatable
    }

    @Test
    void missingImageFailsFastWithThePullError() {
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> deployer(Duration.ofSeconds(150))
                .deploy("k8s-it-noimage", "localhost:5000/minipaas-it-missing:b1", 80, 1, log::add))
                .isInstanceOf(DeploymentFailedException.class)
                .hasMessageContaining("ImagePullBackOff");
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(120));
    }

    @Test
    void appNotListeningOnItsPortTimesOutWithAHint() {
        assertThatThrownBy(() -> deployer(Duration.ofSeconds(15)).deploy("k8s-it-port", NGINX, 81, 1, log::add))
                .isInstanceOf(DeploymentFailedException.class)
                .hasMessageContaining("not ready after 15 s")
                .hasMessageContaining("port 81")
                .hasMessageContaining("Running, not ready");
    }

    @Test
    void crashingAppFailsFastAndItsLastLogLinesAreShown(@TempDir Path dir) throws Exception {
        String image = "localhost:5000/minipaas-it-crash:b1";
        Files.writeString(dir.resolve("Dockerfile"),
                "FROM " + NGINX + "\nCMD [\"sh\", \"-c\", \"echo boom-from-the-app; exit 3\"]\n");
        ProcessRunner docker = new ProcessRunner();
        docker.run(Command.of(Duration.ofMinutes(2), "docker", "build", "-q", "-t", image, dir.toString()), l -> { });
        docker.run(Command.of(Duration.ofMinutes(2), "docker", "push", "-q", image), l -> { });

        assertThatThrownBy(() -> deployer(Duration.ofSeconds(150)).deploy("k8s-it-crash", image, 80, 1, log::add))
                .isInstanceOf(DeploymentFailedException.class)
                .hasMessageContaining("CrashLoopBackOff")
                .hasMessageContaining("last exit code 3");
        assertThat(log).contains("  | boom-from-the-app");
    }

    @Test
    void cancellingStopsTheWait() throws Exception {
        Thread t = Thread.ofPlatform().start(() -> {
            try {
                deployer(Duration.ofSeconds(120)).deploy("k8s-it-cancel", NGINX, 81, 1, log::add);
                log.add("RESULT returned");
            } catch (InterruptedException e) {
                log.add("RESULT interrupted");
            } catch (Exception e) {
                log.add("RESULT " + e);
            }
        });
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (log.stream().noneMatch(l -> l.startsWith("Waiting for the new pod")) && System.nanoTime() < until) {
            Thread.sleep(100);
        }
        t.interrupt();
        t.join(10_000);
        assertThat(t.isAlive()).isFalse();
        assertThat(log).contains("RESULT interrupted");
    }

    private static String httpGet(String url) throws Exception {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        String body = "";
        // Traefik picks up a new Ingress within a moment; retry briefly
        for (int i = 0; i < 20; i++) {
            try {
                HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(3)).build(), HttpResponse.BodyHandlers.ofString());
                body = r.body();
                if (r.statusCode() == 200) {
                    return body;
                }
            } catch (java.io.IOException e) {
                body = e.toString();
            }
            Thread.sleep(500);
        }
        return body;
    }
}
