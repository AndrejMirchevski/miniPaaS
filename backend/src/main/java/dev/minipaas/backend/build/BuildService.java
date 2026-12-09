package dev.minipaas.backend.build;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import dev.minipaas.backend.app.App;
import dev.minipaas.backend.app.AppService;

/** Queues builds and records their progress. All state changes are short transactions. */
@Service
@Transactional(readOnly = true)
public class BuildService {

    private static final Logger log = LoggerFactory.getLogger(BuildService.class);
    static final String RESTART_ERROR = "interrupted by a MiniPaaS restart";
    static final String CANCELLED_ERROR = "cancelled";

    private final BuildRepository builds;
    private final AppService apps;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    public BuildService(BuildRepository builds, AppService apps, ApplicationEventPublisher events, Clock clock) {
        this.builds = builds;
        this.apps = apps;
        this.events = events;
        this.clock = clock;
    }

    /**
     * Queues a deploy of the app. If one is already waiting in the queue, returns that one
     * instead of queuing a duplicate.
     */
    @Transactional
    public Build enqueue(String appName) {
        App app = apps.get(appName);
        return builds.findFirstByAppAndStatusOrderByIdAsc(app, BuildStatus.QUEUED).orElseGet(() -> {
            Build build = builds.save(new Build(app, now()));
            events.publishEvent(new BuildQueuedEvent(build.getId())); // delivered after commit
            return build;
        });
    }

    public Build get(long id) {
        return builds.findById(id).orElseThrow(() -> new BuildNotFoundException(id));
    }

    public List<Build> history(String appName) {
        return builds.findByAppOrderByIdDesc(apps.get(appName));
    }

    // ---- state changes, called by BuildWorker ----------------------------------------

    /** QUEUED → RUNNING. Returns false if the build is no longer queued (then don't run it). */
    @Transactional
    public boolean markRunning(long id) {
        Build build = builds.findByIdForUpdate(id).orElseThrow(() -> new BuildNotFoundException(id));
        if (build.getStatus() != BuildStatus.QUEUED) {
            return false;
        }
        build.start(now());
        return true;
    }

    @Transactional
    public void markStep(long id, BuildStep step) {
        get(id).enterStep(step);
    }

    /** PUSH succeeded: the image is in the registry, whatever happens in DEPLOY. */
    @Transactional
    public void markPushed(long id, String commitSha, String image) {
        get(id).pushed(commitSha, image);
    }

    @Transactional
    public void markSucceeded(long id, String commitSha, String image) {
        get(id).succeed(commitSha, image, now());
    }

    @Transactional
    public void markFinished(long id, BuildStatus status, BuildStep step, String commitSha, String error) {
        get(id).finish(status, step, commitSha, error, now());
    }

    /**
     * Cancels the build if it is still QUEUED (the worker then skips it); any other build is left
     * alone (RUNNING ones are stopped by {@link BuildWorker#cancel}).
     *
     * @return the status the build had before this call
     */
    @Transactional
    public BuildStatus cancelQueued(long id) {
        Build build = builds.findByIdForUpdate(id).orElseThrow(() -> new BuildNotFoundException(id));
        BuildStatus before = build.getStatus();
        if (before == BuildStatus.QUEUED) {
            build.finish(BuildStatus.CANCELLED, null, null, CANCELLED_ERROR, now());
        }
        return before;
    }

    /**
     * After a restart: builds that were RUNNING died with the old process → FAILED.
     * Returns the QUEUED builds, oldest first, so the worker can resume the queue.
     */
    @Transactional
    public List<Long> recoverAfterRestart() {
        for (Build b : builds.findByStatusOrderByIdAsc(BuildStatus.RUNNING)) {
            log.warn("build {} of '{}' was running when MiniPaaS stopped: marking it failed", b.getId(),
                    b.getApp().getName());
            b.finish(BuildStatus.FAILED, null, null, RESTART_ERROR, now());
        }
        return builds.findByStatusOrderByIdAsc(BuildStatus.QUEUED).stream().map(Build::getId).toList();
    }

    private Instant now() {
        return Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    }
}
