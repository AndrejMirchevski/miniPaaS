package dev.minipaas.backend.build;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import dev.minipaas.backend.build.log.BuildLog;
import dev.minipaas.backend.build.log.BuildLogHub;
import dev.minipaas.backend.build.pipeline.BuildContext;
import dev.minipaas.backend.build.pipeline.DeployPipeline;
import dev.minipaas.backend.build.pipeline.FileTrees;
import dev.minipaas.backend.build.pipeline.PipelineListener;
import dev.minipaas.backend.build.pipeline.StepFailedException;
import dev.minipaas.backend.config.MinipaasProperties;

/**
 * Runs queued builds one at a time on a single thread ({@code buildExecutor}); everything
 * else waits in the executor's queue, in order.
 */
@Component
public class BuildWorker {

    private static final Logger log = LoggerFactory.getLogger(BuildWorker.class);

    private final ExecutorService executor;
    private final BuildService builds;
    private final DeployPipeline pipeline;
    private final BuildLogHub logs;
    private final MinipaasProperties props;

    public BuildWorker(@Qualifier("buildExecutor") ExecutorService executor, BuildService builds,
            DeployPipeline pipeline, BuildLogHub logs, MinipaasProperties props) {
        this.executor = executor;
        this.builds = builds;
        this.pipeline = pipeline;
        this.logs = logs;
        this.props = props;
    }

    /** A build was queued: run it once the enqueuing transaction has committed. */
    @TransactionalEventListener
    public void onQueued(BuildQueuedEvent event) {
        submit(event.buildId());
    }

    /**
     * On startup: fail builds that died with the previous process, delete their leftover
     * workspaces, resume the queue.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void resumeAfterRestart() {
        List<Long> queued = builds.recoverAfterRestart();
        deleteStaleWorkspaces();
        if (!queued.isEmpty()) {
            log.info("resuming {} queued build(s): {}", queued.size(), queued);
        }
        queued.forEach(this::submit);
    }

    /**
     * On shutdown (before the DB and the executor are destroyed): interrupt the running build,
     * which kills its process tree and records it as CANCELLED, and wait briefly for that.
     */
    @PreDestroy
    public void stop() throws InterruptedException {
        executor.shutdownNow();
        if (!executor.awaitTermination(15, TimeUnit.SECONDS)) {
            log.warn("the running build did not stop within 15 s; it will be marked failed on the next start");
        }
    }

    /** No build runs before the queue is resumed, so everything in work/ is a leftover. */
    private void deleteStaleWorkspaces() {
        Path workDir = props.workDir();
        if (!Files.isDirectory(workDir)) {
            return;
        }
        try (Stream<Path> leftovers = Files.list(workDir)) {
            for (Path p : leftovers.toList()) {
                log.info("deleting leftover build workspace {}", p);
                FileTrees.deleteRecursively(p);
            }
        } catch (IOException e) {
            log.warn("could not clean {}: {}", workDir, e.toString());
        }
    }

    void submit(long buildId) {
        executor.execute(() -> {
            try {
                run(buildId);
            } catch (RuntimeException | Error e) {
                log.error("build {} crashed the worker task", buildId, e);
            }
        });
    }

    private void run(long buildId) {
        if (!builds.markRunning(buildId)) {
            return; // cancelled or already handled
        }
        Build build = builds.get(buildId);
        BuildLog buildLog = logs.open(buildId);
        BuildContext ctx = new BuildContext(buildId, build.getApp().getName(), build.getGitUrl(),
                build.getSubfolder(), build.getPort(), props.workDir().resolve(Long.toString(buildId)),
                buildLog::append);
        BuildStep[] current = { null };
        try {
            ctx.info("Build " + buildId + " of '" + ctx.appName() + "' started");
            pipeline.run(ctx, new PipelineListener() {
                @Override
                public void stepStarted(BuildStep step) {
                    current[0] = step;
                    builds.markStep(buildId, step);
                }

                @Override
                public void stepSucceeded(BuildStep step, BuildContext c) {
                    if (step == BuildStep.PUSH) {
                        // the image exists in the registry now, even if DEPLOY fails
                        builds.markPushed(buildId, c.commitSha(), c.image());
                    }
                }
            });
            builds.markSucceeded(buildId, ctx.commitSha(), ctx.image());
            ctx.info("SUCCEEDED");
        } catch (StepFailedException e) {
            ctx.info("FAILED in " + e.step() + ": " + e.getMessage());
            builds.markFinished(buildId, BuildStatus.FAILED, e.step(), ctx.commitSha(), e.getMessage());
        } catch (InterruptedException e) {
            ctx.info("CANCELLED");
            builds.markFinished(buildId, BuildStatus.CANCELLED, current[0], ctx.commitSha(), "cancelled");
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log.error("build {} failed unexpectedly", buildId, e);
            ctx.info("FAILED: internal error: " + e);
            builds.markFinished(buildId, BuildStatus.FAILED, current[0], ctx.commitSha(),
                    "internal error: " + e.getMessage());
        } finally {
            logs.close(buildId);
        }
    }
}
