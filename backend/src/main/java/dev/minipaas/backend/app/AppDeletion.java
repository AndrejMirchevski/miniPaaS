package dev.minipaas.backend.app;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import dev.minipaas.backend.build.LocalImages;
import dev.minipaas.backend.build.log.BuildLogHub;
import dev.minipaas.backend.k8s.KubeAppCleaner;
import dev.minipaas.backend.k8s.KubernetesUnreachableException;

/**
 * Deletes an app completely, in an order that never loses track of anything:
 * <ol>
 * <li>refuse while a build is queued or running (409; cancel it first);</li>
 * <li>Kubernetes objects (k3s unreachable → 503, nothing else is deleted, retry later);</li>
 * <li>the app and its builds in the database (busy is checked again: a deploy queued meanwhile → 409);</li>
 * <li>best effort, only logged: build log files, local Docker images.</li>
 * </ol>
 * Not a transaction: each step is safe to repeat, so a failed delete can simply be retried.
 */
@Service
public class AppDeletion {

    private static final Logger log = LoggerFactory.getLogger(AppDeletion.class);

    private final AppService apps;
    private final KubeAppCleaner kube;
    private final BuildLogHub logs;
    private final LocalImages images;

    public AppDeletion(AppService apps, KubeAppCleaner kube, BuildLogHub logs, LocalImages images) {
        this.apps = apps;
        this.kube = kube;
        this.logs = logs;
        this.images = images;
    }

    /**
     * @throws AppNotFoundException           no such app
     * @throws AppBusyException               a build is queued or running
     * @throws KubernetesUnreachableException k3s didn't answer; the app is unchanged
     */
    public void delete(String name) {
        App app = apps.get(name);
        apps.checkNotBusy(app);
        kube.delete(name);
        List<Long> buildIds = apps.delete(name);
        int files = logs.delete(buildIds);
        List<String> tags = images.remove(name);
        log.info("app '{}' deleted: {} build(s), {} log file(s), {} local image tag(s)", name, buildIds.size(),
                files, tags.size());
    }
}
