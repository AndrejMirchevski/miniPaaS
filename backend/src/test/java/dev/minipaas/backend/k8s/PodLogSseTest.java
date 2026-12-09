package dev.minipaas.backend.k8s;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import io.fabric8.kubernetes.client.dsl.LogWatch;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import dev.minipaas.backend.app.App;
import dev.minipaas.backend.app.AppRepository;
import dev.minipaas.backend.build.BuildRepository;
import dev.minipaas.backend.web.SseTestClient;
import dev.minipaas.backend.web.SseTestClient.Event;

/** Pod log following over real HTTP, with a fake Kubernetes log stream. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Timeout(60)
class PodLogSseTest {

    @LocalServerPort
    int port;

    @Autowired
    AppRepository apps;

    @Autowired
    BuildRepository builds;

    @Autowired
    PodLogStreamer streamer;

    @MockitoBean
    PodLogService podLogs;

    @MockitoBean
    RuntimeStatusService runtime;

    final HttpClient http = HttpClient.newHttpClient();
    FakeLogWatch watch;

    /** A Kubernetes log stream the test writes to. */
    static final class FakeLogWatch implements LogWatch {
        final PipedOutputStream feed = new PipedOutputStream();
        final PipedInputStream out;
        final CompletableFuture<Throwable> closed = new CompletableFuture<>();
        volatile boolean closedByServer;

        FakeLogWatch() throws IOException {
            out = new PipedInputStream(feed, 64 * 1024);
        }

        void write(String line) throws IOException {
            feed.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            feed.flush();
        }

        /** The container stopped: Kubernetes ends the stream. */
        void finish(Throwable error) throws IOException {
            feed.close();
            closed.complete(error);
        }

        @Override
        public InputStream getOutput() {
            return out;
        }

        @Override
        public CompletionStage<Throwable> onClose() {
            return closed;
        }

        @Override
        public void close() {
            closedByServer = true;
            closed.complete(null);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        builds.deleteAll();
        apps.deleteAll();
        apps.save(new App("demo", "file:///x", ".", 8080, Instant.now()));
        watch = new FakeLogWatch();
        when(podLogs.follow("demo", 200)).thenReturn(
                new PodLogService.FollowedLog(new PodLogService.PodRef("demo-abc", 7L), watch));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (!streamer.isRunning()) {
            streamer.start();
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> streamer.openStreams() == 0);
        http.close();
    }

    private SseTestClient follow() throws Exception {
        return new SseTestClient(http, "http://127.0.0.1:" + port + "/api/apps/demo/logs?follow=true", Map.of());
    }

    @Test
    void podThenLinesThenEndWhenTheContainerStops() throws Exception {
        try (SseTestClient sse = follow()) {
            assertThat(sse.status).isEqualTo(200);
            Event pod = sse.next();
            assertThat(pod.name()).isEqualTo("pod");
            assertThat(pod.data()).contains("\"name\":\"demo-abc\"").contains("\"build\":7");

            watch.write("Started DemoApplication");
            watch.write("x".repeat(PodLogStreamer.MAX_LINE_LENGTH + 10));
            assertThat(sse.next()).isEqualTo(new Event("line", null, "Started DemoApplication"));
            assertThat(sse.next().data()).endsWith(" …[line truncated]");

            watch.finish(null);
            List<Event> rest = sse.rest();
            assertThat(rest).singleElement().satisfies(e -> {
                assertThat(e.name()).isEqualTo("end");
                assertThat(e.data()).contains("the container stopped");
            });
        }
    }

    @Test
    void endCarriesTheErrorKubernetesReported() throws Exception {
        try (SseTestClient sse = follow()) {
            sse.next(); // pod
            watch.finish(new IOException("stream reset"));
            assertThat(sse.rest()).singleElement().satisfies(e -> assertThat(e.data()).contains("stream reset"));
        }
    }

    @Test
    void clientLeavingClosesTheKubernetesStream() throws Exception {
        SseTestClient sse = follow();
        sse.next(); // pod
        sse.close();
        // noticed at the next heartbeat (200 ms in tests)
        await().atMost(Duration.ofSeconds(5)).until(() -> watch.closedByServer);
        await().atMost(Duration.ofSeconds(5)).until(() -> streamer.openStreams() == 0);
    }

    @Test
    void shutdownEndsOpenStreams() throws Exception {
        try (SseTestClient sse = follow()) {
            sse.next(); // pod
            await().until(() -> streamer.openStreams() == 1);
            streamer.stop();
            assertThat(sse.rest()).singleElement().satisfies(e -> {
                assertThat(e.name()).isEqualTo("end");
                assertThat(e.data()).contains("shutting down");
            });
            assertThat(watch.closedByServer).isTrue();
        }
    }

    @Test
    void errorsComeBeforeTheStreamStarts() throws Exception {
        when(podLogs.follow("demo", 200)).thenThrow(new NoPodException("demo"));
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/api/apps/demo/logs?follow=true")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(404);
        assertThat(r.body()).contains("has no pod");
    }
}
