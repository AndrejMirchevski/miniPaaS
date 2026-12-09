package dev.minipaas.backend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;

import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** How often each client really asks an API server that keeps failing (503). */
class KubernetesConfigTest {

    private HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();

    @BeforeEach
    void startFailingApiServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private int requestsFor(int retries, int intervalMs) {
        Config config = new ConfigBuilder().withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .build();
        try (KubernetesClient client = new KubernetesClientBuilder()
                .withConfig(KubernetesConfig.withRetries(config, retries, intervalMs)).build()) {
            assertThatThrownBy(() -> client.pods().inNamespace("x").list())
                    .isInstanceOf(KubernetesClientException.class);
        }
        return requests.get();
    }

    @Test
    void fastClientRetriesOnce() {
        assertThat(requestsFor(KubernetesConfig.RETRIES, 10)).isEqualTo(2);
    }

    @Test
    void deployClientRetriesFiveTimes() {
        // the real interval is 1 s (waits 1+2+4+8+16 s); 10 ms keeps the test fast
        assertThat(requestsFor(KubernetesConfig.DEPLOY_RETRIES, 10)).isEqualTo(6);
    }
}
