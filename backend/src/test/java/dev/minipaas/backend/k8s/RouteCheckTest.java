package dev.minipaas.backend.k8s;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RouteCheckTest {

    HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    /** Answers like Traefik before the route exists for the first {@code placeholders} requests. */
    private String serve(int placeholders, int appStatus) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            boolean placeholder = calls.incrementAndGet() <= placeholders;
            byte[] body = (placeholder ? "no available server\n" : "hello").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(placeholder ? 503 : appStatus, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    @Test
    void waitsUntilTheAppAnswers() throws Exception {
        String url = serve(3, 200);
        assertThat(new RouteCheck().waitUntilRouted(url, Duration.ofSeconds(5), Duration.ofMillis(10))).isTrue();
    }

    @Test
    void anAppErrorStillMeansRouted() throws Exception {
        String url = serve(0, 404);
        assertThat(new RouteCheck().waitUntilRouted(url, Duration.ofSeconds(5), Duration.ofMillis(10))).isTrue();
    }

    @Test
    void givesUpAfterTheDeadline() throws Exception {
        String url = serve(Integer.MAX_VALUE, 200);
        assertThat(new RouteCheck().waitUntilRouted(url, Duration.ofMillis(200), Duration.ofMillis(10))).isFalse();
    }

    @Test
    void recognisesTraefikPlaceholdersOnly() {
        assertThat(RouteCheck.isTraefikPlaceholder(404, "404 page not found\n")).isTrue();
        assertThat(RouteCheck.isTraefikPlaceholder(503, "no available server")).isTrue();
        assertThat(RouteCheck.isTraefikPlaceholder(404, "{\"error\":\"not found\"}")).isFalse();
        assertThat(RouteCheck.isTraefikPlaceholder(503, "maintenance")).isFalse();
    }
}
