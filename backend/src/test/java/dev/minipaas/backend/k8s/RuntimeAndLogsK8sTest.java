package dev.minipaas.backend.k8s;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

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
 * Runtime status and pod logs against real k3s, in the throwaway namespace
 * {@code minipaas-it-rt} (deleted afterwards). Same needs as {@link KubeDeployerTest}.
 * Run with: mvn verify -Dtest.excludedGroups= -Dgroups=k8s
 */
@Tag("k8s")
@Timeout(300)
class RuntimeAndLogsK8sTest {

    static final String NAMESPACE = "minipaas-it-rt";
    static final String NGINX = KubeDeployerTest.NGINX;
    static KubernetesClient client;
    static KubeManifests manifests;
    static RuntimeStatusService runtime;
    static PodLogService logs;

    final List<String> log = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void connect() {
        client = new KubernetesClientBuilder().build();
        manifests = new KubeManifests(KubeManifestsTest.props(NAMESPACE));
        runtime = new RuntimeStatusService(client, manifests);
        logs = new PodLogService(client, manifests);
        KubeDeployerTest.removeNamespace(client, NAMESPACE);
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
    void unknownAppIsNotDeployedAndHasNoLog() {
        assertThat(runtime.status("rt-nothing").state()).isEqualTo(RuntimeState.NOT_DEPLOYED);
        assertThatThrownBy(() -> logs.tail("rt-nothing", 10, false)).isInstanceOf(NoPodException.class);
    }

    @Test
    void runningAppHasStatusTailAndALiveLog() throws Exception {
        String app = "rt-web";
        deployer(Duration.ofSeconds(90)).deploy(app, NGINX, 80, 5, log::add);

        AppRuntime r = runtime.status(app);
        assertThat(r.state()).isEqualTo(RuntimeState.RUNNING);
        assertThat(r.image()).isEqualTo(NGINX);
        assertThat(r.pods()).anySatisfy(p -> {
            assertThat(p.build()).isEqualTo(5L);
            assertThat(p.ready()).isTrue();
        });
        assertThat(runtime.statusOfAll()).containsKey(app);

        PodLogService.Tail tail = logs.tail(app, 50, false);
        assertThat(tail.pod().build()).isEqualTo(5L);
        assertThat(tail.log()).contains("nginx");

        PodLogService.FollowedLog followed = logs.follow(app, 1);
        try (var watch = followed.watch(); BufferedReader in = new BufferedReader(
                new InputStreamReader(watch.getOutput(), StandardCharsets.UTF_8))) {
            HttpClient http = HttpClient.newHttpClient();
            String marker = "/follow-test-" + System.nanoTime();
            // keep requesting until Traefik routes it; each request writes an access-log line
            Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 40; i++) {
                    try {
                        http.send(HttpRequest.newBuilder(URI.create("http://" + app + ".localhost" + marker)).build(),
                                HttpResponse.BodyHandlers.discarding());
                        Thread.sleep(250);
                    } catch (Exception e) {
                        return;
                    }
                }
            });
            String line;
            do {
                line = in.readLine();
            } while (line != null && !line.contains(marker));
            assertThat(line).as("access-log line of the request, followed live").contains("GET " + marker);
        }
    }

    @Test
    void crashingAppIsDownAndThePreviousLogShowsWhy(@TempDir Path dir) throws Exception {
        String image = "localhost:5000/minipaas-it-crash:b2";
        Files.writeString(dir.resolve("Dockerfile"),
                "FROM " + NGINX + "\nCMD [\"sh\", \"-c\", \"echo boom-from-the-app; exit 3\"]\n");
        ProcessRunner docker = new ProcessRunner();
        docker.run(Command.of(Duration.ofMinutes(2), "docker", "build", "-q", "-t", image, dir.toString()), l -> { });
        docker.run(Command.of(Duration.ofMinutes(2), "docker", "push", "-q", image), l -> { });

        String app = "rt-crash";
        assertThatThrownBy(() -> deployer(Duration.ofSeconds(150)).deploy(app, image, 80, 1, log::add))
                .isInstanceOf(DeploymentFailedException.class);

        AppRuntime r = runtime.status(app);
        assertThat(r.state()).isEqualTo(RuntimeState.DOWN);
        assertThat(r.message()).contains("CrashLoopBackOff");
        assertThat(logs.tail(app, 20, true).log()).contains("boom-from-the-app");
    }

    @Test
    void podThatNeverGetsReadyIsStarting() {
        String app = "rt-port";
        assertThatThrownBy(() -> deployer(Duration.ofSeconds(8)).deploy(app, NGINX, 81, 1, log::add))
                .isInstanceOf(DeploymentFailedException.class);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(runtime.status(app).state()).isEqualTo(RuntimeState.STARTING));
        assertThatThrownBy(() -> logs.tail(app, 10, true)).isInstanceOf(PodLogUnavailableException.class);
    }
}
