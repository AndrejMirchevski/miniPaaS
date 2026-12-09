package dev.minipaas.backend.build;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.jayway.jsonpath.JsonPath;

import dev.minipaas.backend.web.SseTestClient;
import dev.minipaas.backend.web.SseTestClient.Event;
import dev.minipaas.backend.app.App;
import dev.minipaas.backend.app.AppRepository;
import dev.minipaas.backend.build.log.BuildLogHub;
import dev.minipaas.backend.build.pipeline.BuildContext;
import dev.minipaas.backend.build.pipeline.DeployPipeline;

/** The SSE endpoint over a real HTTP connection; the pipeline is driven step by step by the test. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Timeout(60)
class BuildLogSseTest {

    @LocalServerPort
    int port;

    @Autowired
    AppRepository apps;

    @Autowired
    BuildRepository builds;

    @Autowired
    BuildService buildService;

    @Autowired
    BuildLogHub hub;

    @MockitoBean
    DeployPipeline pipeline;

    /** Commands for the fake pipeline: a line to log, or DONE to finish the build. */
    final BlockingQueue<String> script = new LinkedBlockingQueue<>();
    static final String DONE = "\u0000done";

    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void setUp() throws Exception {
        builds.deleteAll();
        apps.deleteAll();
        doAnswer(inv -> {
            BuildContext ctx = inv.getArgument(0);
            for (String cmd; !(cmd = script.take()).equals(DONE);) {
                ctx.output(cmd);
            }
            return null;
        }).when(pipeline).run(any(), any());
        apps.save(new App("demo", "file:///x", ".", 8080, java.time.Instant.now()));
        apps.save(new App("other", "file:///x", ".", 8080, java.time.Instant.now()));
    }

    @AfterEach
    void finishBuilds() {
        for (int i = 0; i < 5; i++) {
            script.add(DONE);
        }
        await().atMost(Duration.ofSeconds(10))
                .until(() -> builds.findAll().stream().noneMatch(b -> b.getStatus().isActive()));
        http.close();
    }

    private SseTestClient sse(long buildId, String lastEventId) throws Exception {
        return new SseTestClient(http, "http://127.0.0.1:" + port + "/api/builds/" + buildId + "/logs",
                lastEventId == null ? Map.of() : Map.of("Last-Event-ID", lastEventId));
    }

    private long deploy(String app) {
        return buildService.enqueue(app).getId();
    }

    private void awaitStatus(long id, BuildStatus s) {
        await().atMost(Duration.ofSeconds(10)).until(() -> builds.findById(id).orElseThrow().getStatus() == s);
    }

    private static String status(Event e) {
        return JsonPath.read(e.data(), "$.status");
    }

    private static List<String> lines(List<Event> events) {
        return events.stream().filter(e -> e.name().equals("line")).map(Event::data).toList();
    }

    // ---- tests ---------------------------------------------------------------------

    @Test
    void finishedBuildIsReplayedWithLineIdsThenEnds() throws Exception {
        long id = deploy("demo");
        script.addAll(List.of("one", "two", DONE));
        awaitStatus(id, BuildStatus.SUCCEEDED);

        try (SseTestClient sse = sse(id, null)) {
            assertThat(sse.status).isEqualTo(200);
            Event first = sse.next();
            assertThat(first.name()).isEqualTo("build");
            assertThat(status(first)).isEqualTo("SUCCEEDED");
            List<Event> rest = sse.rest();
            assertThat(lines(rest)).containsSubsequence("one", "two").last().isEqualTo("[minipaas] SUCCEEDED");
            List<Event> lineEvents = rest.stream().filter(e -> e.name().equals("line")).toList();
            for (int i = 0; i < lineEvents.size(); i++) {
                assertThat(lineEvents.get(i).id()).isEqualTo(Integer.toString(i + 1));
            }
            assertThat(rest.getLast().name()).isEqualTo("end");
            assertThat(status(rest.getLast())).isEqualTo("SUCCEEDED");
        }
    }

    @Test
    void runningBuildIsFollowedLiveUntilItEnds() throws Exception {
        long id = deploy("demo");
        script.add("before connect");
        awaitStatus(id, BuildStatus.RUNNING);
        await().until(() -> hub.isLive(id));

        try (SseTestClient sse = sse(id, null)) {
            assertThat(status(sse.next())).isEqualTo("RUNNING");
            assertThat(sse.next().data()).isEqualTo("[minipaas] Build " + id + " of 'demo' started");
            assertThat(sse.next().data()).isEqualTo("before connect");
            script.add("while connected");               // arrives live
            assertThat(sse.next().data()).isEqualTo("while connected");
            script.add(DONE);
            List<Event> rest = sse.rest();
            assertThat(lines(rest)).containsExactly("[minipaas] SUCCEEDED");
            assertThat(status(rest.getLast())).isEqualTo("SUCCEEDED");
        }
    }

    @Test
    void queuedBuildWaitsAndThenStreamsFromTheFirstLine() throws Exception {
        long blocker = deploy("other");                // occupies the single worker
        awaitStatus(blocker, BuildStatus.RUNNING);
        long id = deploy("demo");

        try (SseTestClient sse = sse(id, null)) {
            assertThat(status(sse.next())).isEqualTo("QUEUED");
            await().until(() -> hub.subscriberCount(id) == 1); // waiting for the log to open
            script.add(DONE);                          // blocker finishes → demo starts
            script.add("demo line");
            script.add(DONE);
            List<Event> rest = sse.rest();
            assertThat(lines(rest)).containsExactly(
                    "[minipaas] Build " + id + " of 'demo' started", "demo line", "[minipaas] SUCCEEDED");
            assertThat(rest.getFirst().id()).isEqualTo("1");
        }
    }

    @Test
    void lastEventIdResumesAfterThatLine() throws Exception {
        long id = deploy("demo");
        script.addAll(List.of("two", "three", "four", DONE));
        awaitStatus(id, BuildStatus.SUCCEEDED);

        try (SseTestClient sse = sse(id, "2")) {
            sse.next(); // build
            List<Event> rest = sse.rest();
            assertThat(rest.getFirst().id()).isEqualTo("3");
            assertThat(lines(rest)).startsWith("three", "four");
        }
    }

    @Test
    void disconnectedClientIsUnsubscribedAndTheBuildCarriesOn() throws Exception {
        long id = deploy("demo");
        awaitStatus(id, BuildStatus.RUNNING);
        await().until(() -> hub.isLive(id));
        SseTestClient sse = sse(id, null);
        sse.next(); // build
        await().until(() -> hub.subscriberCount(id) == 1);

        sse.close();
        for (int i = 0; i < 50 && hub.subscriberCount(id) > 0; i++) {
            script.add("line " + i);                   // writes reveal the dead connection
            Thread.sleep(100);
        }
        assertThat(hub.subscriberCount(id)).isZero();
        script.add(DONE);
        awaitStatus(id, BuildStatus.SUCCEEDED);
    }

    @Test
    void heartbeatDetectsAClientThatLeftAnIdleQueuedBuild() throws Exception {
        long blocker = deploy("other");
        awaitStatus(blocker, BuildStatus.RUNNING);
        long id = deploy("demo"); // stays queued: no log lines will ever reveal the dead client
        SseTestClient sse = sse(id, null);
        sse.next();
        await().until(() -> hub.subscriberCount(id) == 1);
        sse.close();
        await().atMost(Duration.ofSeconds(5)).until(() -> hub.subscriberCount(id) == 0);
    }

    @Test
    void idleStreamSendsKeepaliveComments() throws Exception {
        long blocker = deploy("other");
        awaitStatus(blocker, BuildStatus.RUNNING);
        HttpResponse<java.util.stream.Stream<String>> r = http.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/api/builds/" + blocker + "/logs")).build(),
                HttpResponse.BodyHandlers.ofLines());
        try (var lines = r.body()) {
            assertThat(lines.filter(l -> l.startsWith(":")).findFirst()).hasValue(":keepalive");
        }
    }

    @Test
    void unknownBuildIs404() throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/api/builds/999999/logs")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(404);
    }

    @Test
    void streamOfABuildThatNeverStartsEndsWhenItIsClosed() throws Exception {
        long blocker = deploy("other");
        awaitStatus(blocker, BuildStatus.RUNNING);
        long id = deploy("demo");
        try (SseTestClient sse = sse(id, null)) {
            assertThat(status(sse.next())).isEqualTo("QUEUED");
            await().until(() -> hub.subscriberCount(id) == 1);
            // what cancelling a queued build will do (stage 9): mark it and close its (unopened) log
            buildService.markFinished(id, BuildStatus.CANCELLED, null, null, "cancelled");
            hub.close(id);
            List<Event> rest = sse.rest();
            assertThat(lines(rest)).isEmpty();
            assertThat(status(rest.getLast())).isEqualTo("CANCELLED");
        }
    }
}
