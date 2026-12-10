package dev.minipaas.backend.build;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.jayway.jsonpath.JsonPath;

import dev.minipaas.backend.app.App;
import dev.minipaas.backend.app.AppRepository;
import dev.minipaas.backend.build.pipeline.BuildContext;
import dev.minipaas.backend.build.pipeline.DeployPipeline;
import dev.minipaas.backend.build.pipeline.PipelineListener;
import dev.minipaas.backend.k8s.AppRuntime;
import dev.minipaas.backend.k8s.KubeAppCleaner;
import dev.minipaas.backend.k8s.RuntimeStatusService;
import dev.minipaas.backend.build.pipeline.PipelineTestAccess;
import dev.minipaas.backend.build.pipeline.StepFailedException;
import dev.minipaas.backend.config.MinipaasProperties;

/** Queue, worker and API with the real Spring context; only the pipeline is scripted. */
@SpringBootTest
@AutoConfigureMockMvc
class BuildFlowTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    AppRepository apps;

    @Autowired
    BuildRepository builds;

    @Autowired
    BuildWorker worker;

    @Autowired
    MinipaasProperties props;

    @MockitoBean
    DeployPipeline pipeline;

    /** Never ask the real cluster from these tests: nothing is deployed. */
    @MockitoBean
    RuntimeStatusService runtime;

    @MockitoBean
    KubeAppCleaner kubeCleaner;

    @MockitoBean
    LocalImages localImages;

    interface Script {
        void run(BuildContext ctx, PipelineListener onStep) throws Exception;
    }

    /** What the fake pipeline does; set per test. Default: a quick successful build. */
    volatile Script script;
    final CountDownLatch release = new CountDownLatch(1);

    static final Script SUCCESS = (ctx, onStep) -> {
        for (BuildStep s : List.of(BuildStep.CLONE, BuildStep.WARM, BuildStep.BUILD, BuildStep.PUSH)) {
            onStep.stepStarted(s);
            ctx.info("doing " + s);
        }
        PipelineTestAccess.setResult(ctx, "a".repeat(40), "localhost:5000/" + ctx.appName() + ":b" + ctx.buildId());
    };

    @BeforeEach
    void setUp() throws Exception {
        builds.deleteAll();
        apps.deleteAll();
        script = SUCCESS;
        org.mockito.Mockito.when(runtime.status(org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(AppRuntime.notDeployed());
        org.mockito.Mockito.when(runtime.statusOfAll()).thenReturn(java.util.Map.of());
        doAnswer(inv -> {
            script.run(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(pipeline).run(any(), any());
        register("demo");
    }

    @AfterEach
    void finishBuilds() {
        release.countDown();
        await().atMost(Duration.ofSeconds(10)).until(() -> builds.findAll().stream()
                .noneMatch(b -> b.getStatus().isActive()));
    }

    private void register(String name) throws Exception {
        mvc.perform(post("/api/apps").contentType(MediaType.APPLICATION_JSON).content("""
                {"name": "%s", "gitUrl": "file:///home/andrej/minipaas", "subfolder": "demo-app"}"""
                .formatted(name))).andExpect(status().isCreated());
    }

    private long deploy(String app) throws Exception {
        String body = mvc.perform(post("/api/apps/" + app + "/deploy"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    private BuildStatus statusOf(long id) {
        return builds.findById(id).orElseThrow().getStatus();
    }

    private void awaitStatus(long id, BuildStatus expected) {
        await().atMost(Duration.ofSeconds(10)).until(() -> statusOf(id) == expected);
    }

    private void blockUntilReleased(PipelineListener onStep, BuildStep step) throws InterruptedException {
        onStep.stepStarted(step);
        assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void deployIsAcceptedAndRunsToSuccess() throws Exception {
        mvc.perform(post("/api/apps/demo/deploy"))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location", org.hamcrest.Matchers.matchesPattern("/api/builds/\\d+")))
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.app").value("demo"))
                .andExpect(jsonPath("$.subfolder").value("demo-app"));
        long id = builds.findAll().getFirst().getId();
        awaitStatus(id, BuildStatus.SUCCEEDED);

        mvc.perform(get("/api/builds/" + id))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.step").value("PUSH"))
                .andExpect(jsonPath("$.commitSha").value("a".repeat(40)))
                .andExpect(jsonPath("$.image").value("localhost:5000/demo:b" + id))
                .andExpect(jsonPath("$.startedAt").isString())
                .andExpect(jsonPath("$.finishedAt").isString())
                .andExpect(jsonPath("$.durationSeconds").isNumber())
                .andExpect(jsonPath("$.error").doesNotExist());
        mvc.perform(get("/api/builds/" + id + "/log"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_PLAIN))
                .andExpect(content().string(org.hamcrest.Matchers.stringContainsInOrder(
                        "Build " + id + " of 'demo' started", "doing CLONE", "doing PUSH", "SUCCEEDED")));
        mvc.perform(get("/api/apps/demo"))
                .andExpect(jsonPath("$.status").value("NOT_DEPLOYED")) // the fake pipeline deploys nothing
                .andExpect(jsonPath("$.lastBuild.id").value(id))
                .andExpect(jsonPath("$.lastBuild.status").value("SUCCEEDED"));
    }

    @Test
    void runningBuildShowsItsCurrentStepAndAppIsBuilding() throws Exception {
        script = (ctx, onStep) -> blockUntilReleased(onStep, BuildStep.WARM);
        long id = deploy("demo");
        await().atMost(Duration.ofSeconds(10))
                .until(() -> builds.findById(id).orElseThrow().getStep() == BuildStep.WARM);
        mvc.perform(get("/api/builds/" + id))
                .andExpect(jsonPath("$.status").value("RUNNING"))
                .andExpect(jsonPath("$.step").value("WARM"));
        mvc.perform(get("/api/apps")).andExpect(jsonPath("$[0].status").value("BUILDING"));
        release.countDown();
        awaitStatus(id, BuildStatus.SUCCEEDED);
    }

    @Test
    void buildsRunStrictlyOneAtATimeInOrder() throws Exception {
        register("second");
        AtomicInteger running = new AtomicInteger();
        AtomicInteger maxRunning = new AtomicInteger();
        List<String> order = new CopyOnWriteArrayList<>();
        script = (ctx, onStep) -> {
            maxRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
            order.add(ctx.appName());
            try {
                blockUntilReleased(onStep, BuildStep.CLONE);
            } finally {
                running.decrementAndGet();
            }
        };
        long first = deploy("demo");
        long second = deploy("second");
        awaitStatus(first, BuildStatus.RUNNING);
        Thread.sleep(300); // give a (wrongly) parallel worker time to start the second build
        assertThat(statusOf(second)).isEqualTo(BuildStatus.QUEUED);

        release.countDown();
        awaitStatus(second, BuildStatus.SUCCEEDED);
        assertThat(statusOf(first)).isEqualTo(BuildStatus.SUCCEEDED);
        assertThat(maxRunning.get()).isEqualTo(1);
        assertThat(order).containsExactly("demo", "second");
    }

    @Test
    void secondDeployWhileQueuedReturnsTheSameBuild() throws Exception {
        register("blocker");
        script = (ctx, onStep) -> {
            if (ctx.appName().equals("blocker")) {
                blockUntilReleased(onStep, BuildStep.CLONE);
            }
        };
        long blocking = deploy("blocker");
        awaitStatus(blocking, BuildStatus.RUNNING);
        long a = deploy("demo");
        long b = deploy("demo");
        assertThat(b).isEqualTo(a);
        assertThat(builds.count()).isEqualTo(2);
        release.countDown();
        awaitStatus(a, BuildStatus.SUCCEEDED);
        long c = deploy("demo"); // nothing queued any more → a new build
        assertThat(c).isNotEqualTo(a);
        awaitStatus(c, BuildStatus.SUCCEEDED);
    }

    @Test
    void failedStepIsRecordedWithStepAndMessage() throws Exception {
        script = (ctx, onStep) -> {
            onStep.stepStarted(BuildStep.CLONE);
            onStep.stepStarted(BuildStep.BUILD);
            throw new StepFailedException(BuildStep.BUILD, "docker build failed: 'docker' exited with code 1");
        };
        long id = deploy("demo");
        awaitStatus(id, BuildStatus.FAILED);
        mvc.perform(get("/api/builds/" + id))
                .andExpect(jsonPath("$.step").value("BUILD"))
                .andExpect(jsonPath("$.error").value("docker build failed: 'docker' exited with code 1"));
        mvc.perform(get("/api/builds/" + id + "/log"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString(
                        "FAILED in BUILD: docker build failed")));
        mvc.perform(get("/api/apps/demo")).andExpect(jsonPath("$.status").value("FAILED"));
    }

    @Test
    void imageIsRecordedOncePushSucceededEvenIfDeployFails() throws Exception {
        script = (ctx, onStep) -> {
            onStep.stepStarted(BuildStep.PUSH);
            PipelineTestAccess.setResult(ctx, "b".repeat(40), "localhost:5000/demo:b" + ctx.buildId());
            onStep.stepSucceeded(BuildStep.PUSH, ctx);
            onStep.stepStarted(BuildStep.DEPLOY);
            throw new StepFailedException(BuildStep.DEPLOY, "'demo' did not become ready");
        };
        long id = deploy("demo");
        awaitStatus(id, BuildStatus.FAILED);
        mvc.perform(get("/api/builds/" + id))
                .andExpect(jsonPath("$.step").value("DEPLOY"))
                .andExpect(jsonPath("$.commitSha").value("b".repeat(40)))
                .andExpect(jsonPath("$.image").value("localhost:5000/demo:b" + id));
    }

    @Test
    void failedBuildBeforePushHasNoImage() throws Exception {
        script = (ctx, onStep) -> {
            onStep.stepStarted(BuildStep.BUILD);
            PipelineTestAccess.setResult(ctx, "c".repeat(40), "localhost:5000/demo:b" + ctx.buildId());
            throw new StepFailedException(BuildStep.BUILD, "docker build failed");
        };
        long id = deploy("demo");
        awaitStatus(id, BuildStatus.FAILED);
        mvc.perform(get("/api/builds/" + id)).andExpect(jsonPath("$.image").doesNotExist());
    }

    @Test
    void unexpectedExceptionFailsTheBuildAndTheWorkerKeepsGoing() throws Exception {
        script = (ctx, onStep) -> {
            onStep.stepStarted(BuildStep.CLONE);
            throw new IllegalStateException("boom");
        };
        long id = deploy("demo");
        awaitStatus(id, BuildStatus.FAILED);
        assertThat(builds.findById(id).orElseThrow().getError()).isEqualTo("internal error: boom");

        script = SUCCESS;
        long next = deploy("demo");
        awaitStatus(next, BuildStatus.SUCCEEDED);
    }

    @Test
    void historyIsNewestFirst() throws Exception {
        long first = deploy("demo");
        awaitStatus(first, BuildStatus.SUCCEEDED);
        long second = deploy("demo");
        awaitStatus(second, BuildStatus.SUCCEEDED);
        mvc.perform(get("/api/apps/demo/builds"))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value(second))
                .andExpect(jsonPath("$[1].id").value(first));
    }

    @Test
    void unknownAppOrBuildIs404() throws Exception {
        mvc.perform(post("/api/apps/nope/deploy")).andExpect(status().isNotFound());
        mvc.perform(get("/api/apps/nope/builds")).andExpect(status().isNotFound());
        mvc.perform(get("/api/builds/999999")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Build 999999 not found"));
        mvc.perform(get("/api/builds/999999/log")).andExpect(status().isNotFound());
    }

    @Test
    void deleteIsRefusedWhileBuildingThenRemovesHistory() throws Exception {
        script = (ctx, onStep) -> blockUntilReleased(onStep, BuildStep.CLONE);
        long id = deploy("demo");
        awaitStatus(id, BuildStatus.RUNNING);
        mvc.perform(delete("/api/apps/demo"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("queued or running")));

        org.mockito.Mockito.verifyNoInteractions(kubeCleaner); // refused before touching k3s

        release.countDown();
        awaitStatus(id, BuildStatus.SUCCEEDED);
        assertThat(props.buildLogDir().resolve(id + ".log")).exists();
        mvc.perform(delete("/api/apps/demo")).andExpect(status().isNoContent());
        assertThat(builds.count()).isZero();
        assertThat(props.buildLogDir().resolve(id + ".log")).doesNotExist();
        org.mockito.Mockito.verify(kubeCleaner).delete("demo");
        org.mockito.Mockito.verify(localImages).remove("demo");
    }

    // ---- cancel -------------------------------------------------------------------------

    @Test
    void cancelledQueuedBuildIsSkippedByTheWorker() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        script = (ctx, onStep) -> {
            runs.incrementAndGet();
            blockUntilReleased(onStep, BuildStep.CLONE);
        };
        long first = deploy("demo");
        awaitStatus(first, BuildStatus.RUNNING);
        register("other");
        long queued = deploy("other");

        mvc.perform(post("/api/builds/" + queued + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.step").doesNotExist())
                .andExpect(jsonPath("$.error").value("cancelled"));

        release.countDown();
        long third = deploy("other"); // a new deploy, not the cancelled one
        assertThat(third).isNotEqualTo(queued);
        awaitStatus(third, BuildStatus.SUCCEEDED); // builds run in order: the cancelled one was skipped
        assertThat(runs).hasValue(2);
        assertThat(statusOf(queued)).isEqualTo(BuildStatus.CANCELLED);
        mvc.perform(get("/api/builds/" + queued + "/log")).andExpect(content().string(""));
    }

    @Test
    void cancelInterruptsTheRunningBuild() throws Exception {
        script = (ctx, onStep) -> blockUntilReleased(onStep, BuildStep.BUILD); // never released
        long id = deploy("demo");
        await().atMost(Duration.ofSeconds(10)).until(() -> builds.findById(id).orElseThrow().getStep() == BuildStep.BUILD);

        mvc.perform(post("/api/builds/" + id + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.step").value("BUILD"))
                .andExpect(jsonPath("$.error").value("cancelled"));
        mvc.perform(get("/api/builds/" + id + "/log"))
                .andExpect(content().string(org.hamcrest.Matchers.endsWith("CANCELLED\n")));

        long next = deploy("demo"); // the worker goes on
        release.countDown();
        script = SUCCESS;
        awaitStatus(next, BuildStatus.SUCCEEDED);
    }

    @Test
    void cancelOnceDeployHasStartedIs409AndTheBuildGoesOn() throws Exception {
        AtomicBoolean interrupted = new AtomicBoolean();
        script = (ctx, onStep) -> {
            onStep.stepStarted(BuildStep.DEPLOY);
            try {
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                interrupted.set(true);
                throw e;
            }
        };
        long id = deploy("demo");
        await().atMost(Duration.ofSeconds(10)).until(() -> builds.findById(id).orElseThrow().getStep() == BuildStep.DEPLOY);

        mvc.perform(post("/api/builds/" + id + "/cancel"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Build " + id + " can no longer be cancelled: the DEPLOY step "
                        + "has started and k3s is rolling out the new version. Wait for the build to finish."));
        assertThat(statusOf(id)).isEqualTo(BuildStatus.RUNNING);

        release.countDown();
        awaitStatus(id, BuildStatus.SUCCEEDED);
        assertThat(interrupted).isFalse();
    }

    @Test
    void cancelThatArrivesJustBeforeDeployKeepsDeployFromStarting() throws Exception {
        AtomicBoolean deployRan = new AtomicBoolean();
        script = (ctx, onStep) -> {
            onStep.stepStarted(BuildStep.PUSH);
            try { // PUSH finishes despite the interrupt, like a step that doesn't check it
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                // the cancel arrived; go on to DEPLOY, which must refuse to start
            }
            onStep.stepStarted(BuildStep.DEPLOY);
            deployRan.set(true);
        };
        long id = deploy("demo");
        await().atMost(Duration.ofSeconds(10)).until(() -> builds.findById(id).orElseThrow().getStep() == BuildStep.PUSH);

        Build b = worker.cancel(id, Duration.ofSeconds(10));

        assertThat(b.getStatus()).isEqualTo(BuildStatus.CANCELLED);
        assertThat(b.getStep()).isEqualTo(BuildStep.PUSH);
        assertThat(deployRan).isFalse();
    }

    @Test
    void buildThatDoesNotStopInTimeIsStillRunning() throws Exception {
        CountDownLatch interrupted = new CountDownLatch(1);
        script = (ctx, onStep) -> {
            onStep.stepStarted(BuildStep.BUILD);
            while (true) {
                try {
                    if (release.await(10, TimeUnit.SECONDS)) {
                        return;
                    }
                } catch (InterruptedException e) {
                    interrupted.countDown(); // ignores the cancel, like a step stuck in a native call
                }
            }
        };
        long id = deploy("demo");
        await().atMost(Duration.ofSeconds(10)).until(() -> builds.findById(id).orElseThrow().getStep() == BuildStep.BUILD);

        Build b = worker.cancel(id, Duration.ofMillis(200));

        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(b.getStatus()).isEqualTo(BuildStatus.RUNNING); // the controller answers 202
        release.countDown();
        awaitStatus(id, BuildStatus.SUCCEEDED); // the cancel came too late: the build's result stands
    }

    @Test
    void cancellingAFinishedBuildIs409() throws Exception {
        long id = deploy("demo");
        awaitStatus(id, BuildStatus.SUCCEEDED);
        mvc.perform(post("/api/builds/" + id + "/cancel"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Build " + id + " has already finished (SUCCEEDED)"));
        mvc.perform(post("/api/builds/999999/cancel")).andExpect(status().isNotFound());
    }

    @Test
    void restartFailsRunningBuildsAndResumesQueuedOnes() throws Exception {
        App app = apps.findByName("demo").orElseThrow();
        Build died = new Build(app, Instant.now());
        died.start(Instant.now()); // was RUNNING when the old process stopped
        died = builds.save(died);
        Build waiting = builds.save(new Build(app, Instant.now()));

        worker.resumeAfterRestart();

        Build failed = builds.findById(died.getId()).orElseThrow();
        assertThat(failed.getStatus()).isEqualTo(BuildStatus.FAILED);
        assertThat(failed.getError()).isEqualTo(BuildService.RESTART_ERROR);
        awaitStatus(waiting.getId(), BuildStatus.SUCCEEDED);
    }

    @Test
    void restartDeletesLeftoverWorkspaces() throws Exception {
        Path stale = props.workDir().resolve("12345/src/demo-app");
        Files.createDirectories(stale);
        Files.writeString(stale.resolve("pom.xml"), "<project/>");
        worker.resumeAfterRestart();
        assertThat(props.workDir()).isEmptyDirectory();
    }

    @Test
    @DirtiesContext // stops this context's build executor
    void shutdownCancelsTheRunningBuildAndRecordsIt() throws Exception {
        script = (ctx, onStep) -> blockUntilReleased(onStep, BuildStep.BUILD); // never released
        long id = deploy("demo");
        awaitStatus(id, BuildStatus.RUNNING);

        register("other");
        long queued = deploy("other");

        worker.stop(); // what Spring calls on SIGTERM

        Build b = builds.findById(id).orElseThrow();
        assertThat(b.getStatus()).isEqualTo(BuildStatus.CANCELLED);
        assertThat(b.getStep()).isEqualTo(BuildStep.BUILD);
        assertThat(b.getError()).isEqualTo("cancelled");
        assertThat(statusOf(queued)).isEqualTo(BuildStatus.QUEUED); // resumed after the restart

        Build q = builds.findById(queued).orElseThrow(); // let @AfterEach see no active build
        q.finish(BuildStatus.CANCELLED, null, null, "test cleanup", Instant.now());
        builds.save(q);
    }

    @Test
    void longErrorsAreTruncated() {
        App app = apps.findByName("demo").orElseThrow();
        Build b = new Build(app, Instant.now());
        b.finish(BuildStatus.FAILED, BuildStep.BUILD, null, "x".repeat(5000), Instant.now());
        assertThat(b.getError()).hasSize(Build.MAX_ERROR_LENGTH).endsWith("…");
    }
}
