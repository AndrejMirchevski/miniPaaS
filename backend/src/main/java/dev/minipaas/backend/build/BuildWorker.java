package dev.minipaas.backend.build;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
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
 *
 * <p>Cancelling a running build interrupts the worker thread (that kills the build's process
 * tree, see {@code ProcessRunner}). The interrupt only lands while the pipeline runs, never
 * during the worker's own database writes: a connection can't be taken from the pool by an
 * interrupted thread. See {@link RunningBuild}.
 */
@Component
public class BuildWorker {

    private static final Logger log = LoggerFactory.getLogger(BuildWorker.class);

    private final ExecutorService executor;
    private final BuildService builds;
    private final DeployPipeline pipeline;
    private final BuildLogHub logs;
    private final MinipaasProperties props;

    static final Duration STOP_WAIT = Duration.ofSeconds(15);

    /** Guarded by {@code this}. */
    private RunningBuild current;
    /** Guarded by {@code this}: set on shutdown; no further build starts. */
    private boolean stopping;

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
     * Stops the running build, if it is still QUEUED or RUNNING: a queued build is marked
     * CANCELLED (its SSE clients get {@code end}); a running one is interrupted and this waits up
     * to {@code wait} for it to finish.
     *
     * @return the build as it is now: CANCELLED, still RUNNING (didn't stop within {@code wait}),
     *         or another final state (it finished by itself meanwhile)
     * @throws BuildNotFoundException      unknown id
     * @throws BuildNotCancellableException the build had already finished
     */
    public Build cancel(long buildId, Duration wait) {
        BuildStatus before = builds.cancelQueued(buildId);
        switch (before) {
            case QUEUED -> {
                log.info("build {} cancelled while queued", buildId);
                logs.close(buildId); // ends SSE clients waiting for the log to open
            }
            case RUNNING -> {
                RunningBuild running;
                synchronized (this) {
                    running = current;
                }
                // registered before RUNNING was committed, unregistered after it ended: if it's
                // not the current build, it has just finished
                if (running != null && running.buildId == buildId) {
                    log.info("cancelling running build {}", buildId);
                    running.cancel();
                    running.awaitFinished(wait);
                }
            }
            default -> throw new BuildNotCancellableException(buildId, before);
        }
        return builds.get(buildId);
    }

    /**
     * On shutdown (before the DB and the executor are destroyed): cancel the running build,
     * which kills its process tree and records it as CANCELLED, and wait briefly for that.
     * Queued builds stay QUEUED and are resumed on the next start.
     */
    @PreDestroy
    public void stop() throws InterruptedException {
        RunningBuild running;
        synchronized (this) {
            stopping = true;
            running = current;
        }
        if (running != null) {
            running.cancel();
        }
        executor.shutdown(); // queued tasks still run, but return at once (stopping)
        if (!executor.awaitTermination(STOP_WAIT.toSeconds(), TimeUnit.SECONDS)) {
            log.warn("the running build did not stop within {} s; it will be marked failed on the next start",
                    STOP_WAIT.toSeconds());
            executor.shutdownNow();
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
        RunningBuild running = new RunningBuild(buildId, Thread.currentThread());
        synchronized (this) {
            if (stopping) {
                return; // stays QUEUED, resumed after the restart
            }
            current = running;
        }
        try {
            run(running);
        } finally {
            synchronized (this) {
                current = null;
            }
            running.finished.countDown();
        }
    }

    private void run(RunningBuild running) {
        long buildId = running.buildId;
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
            running.allowInterrupts();
            try {
                pipeline.run(ctx, new PipelineListener() {
                    @Override
                    public void stepStarted(BuildStep step) {
                        current[0] = step;
                        running.uninterruptibly(() -> builds.markStep(buildId, step));
                    }

                    @Override
                    public void stepSucceeded(BuildStep step, BuildContext c) {
                        if (step == BuildStep.PUSH) {
                            // the image exists in the registry now, even if DEPLOY fails
                            running.uninterruptibly(() -> builds.markPushed(buildId, c.commitSha(), c.image()));
                        }
                    }
                });
            } finally {
                running.forbidInterrupts(); // a cancel that comes too late is dropped
            }
            builds.markSucceeded(buildId, ctx.commitSha(), ctx.image());
            ctx.info("SUCCEEDED");
        } catch (StepFailedException e) {
            ctx.info("FAILED in " + e.step() + ": " + e.getMessage());
            builds.markFinished(buildId, BuildStatus.FAILED, e.step(), ctx.commitSha(), e.getMessage());
        } catch (InterruptedException e) {
            if (current[0] == BuildStep.DEPLOY) {
                ctx.info("Note: the new Deployment was already applied to k3s; Kubernetes keeps rolling it out "
                        + "(the previous pod, if any, serves until the new one is ready)");
            }
            ctx.info("CANCELLED");
            builds.markFinished(buildId, BuildStatus.CANCELLED, current[0], ctx.commitSha(),
                    BuildService.CANCELLED_ERROR);
        } catch (RuntimeException e) {
            log.error("build {} failed unexpectedly", buildId, e);
            ctx.info("FAILED: internal error: " + e);
            builds.markFinished(buildId, BuildStatus.FAILED, current[0], ctx.commitSha(),
                    "internal error: " + e.getMessage());
        } finally {
            logs.close(buildId);
        }
    }

    /**
     * The build on the worker thread, and the gate for cancel interrupts: {@link #cancel()} only
     * interrupts while interrupts are allowed (the pipeline runs); otherwise the request waits
     * until they are allowed again ({@link #uninterruptibly}) or is dropped (after the pipeline).
     * All methods but {@link #cancel()} and {@link #awaitFinished} run on the worker thread.
     */
    static final class RunningBuild {

        final long buildId;
        private final Thread thread;
        private final CountDownLatch finished = new CountDownLatch(1);
        private boolean interruptible;   // guarded by this
        private boolean cancelRequested; // guarded by this

        RunningBuild(long buildId, Thread thread) {
            this.buildId = buildId;
            this.thread = thread;
        }

        synchronized void cancel() {
            cancelRequested = true;
            if (interruptible) {
                thread.interrupt();
            }
        }

        synchronized void allowInterrupts() {
            interruptible = true;
            if (cancelRequested) {
                thread.interrupt();
            }
        }

        /** Returns whether an interrupt was pending (it is cleared). */
        synchronized boolean forbidInterrupts() {
            interruptible = false;
            return Thread.interrupted();
        }

        /** Runs a short database write with interrupts held back, then delivers them. */
        void uninterruptibly(Runnable write) {
            boolean pending = forbidInterrupts();
            try {
                write.run();
            } finally {
                synchronized (this) {
                    interruptible = true;
                    if (pending || cancelRequested) {
                        thread.interrupt();
                    }
                }
            }
        }

        /** Waits until the worker is done with this build, at most {@code wait}. */
        void awaitFinished(Duration wait) {
            try {
                finished.await(wait.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
