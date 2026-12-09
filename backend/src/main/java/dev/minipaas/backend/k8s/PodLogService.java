package dev.minipaas.backend.k8s;

import java.util.Comparator;
import java.util.List;

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.ContainerResource;
import io.fabric8.kubernetes.client.dsl.LogWatch;
import io.fabric8.kubernetes.client.dsl.TimeTailPrettyLoggable;

import org.springframework.stereotype.Service;

/**
 * Logs of an app's container. An app has one pod, except during a rollout or a crash; the log
 * comes from the "current" pod: not shutting down, ready before not ready, newest first. With
 * {@code previous}, from the last run of a crashed container (where a crash loop's error is).
 */
@Service
public class PodLogService {

    public static final int MAX_TAIL = 10_000;
    /** Caps a tail request; a few long lines must not load megabytes into memory. */
    static final int MAX_TAIL_BYTES = 4 * 1024 * 1024;

    private final KubernetesClient client;
    private final KubeManifests manifests;

    public PodLogService(KubernetesClient client, KubeManifests manifests) {
        this.client = client;
        this.manifests = manifests;
    }

    /** The pod a log request is answered from, and the build it runs. */
    public record PodRef(String name, Long build) {
    }

    /** A followed log: lines arrive on {@code watch.getOutput()} until the container stops. */
    public record FollowedLog(PodRef pod, LogWatch watch) {
    }

    public record Tail(PodRef pod, String log) {
    }

    public Tail tail(String app, int lines, boolean previous) {
        PodRef pod = pickPod(app, previous);
        try {
            // fabric8 offers either a byte limit or the previous container, not both
            TimeTailPrettyLoggable source = previous
                    ? container(pod).terminated()
                    : container(pod).limitBytes(MAX_TAIL_BYTES);
            String log = source.tailingLines(lines).getLog();
            return new Tail(pod, log == null ? "" : log);
        } catch (KubernetesClientException e) {
            throw translate(e, pod);
        }
    }

    /** The caller must close the watch. */
    public FollowedLog follow(String app, int lines) {
        PodRef pod = pickPod(app, false);
        try {
            return new FollowedLog(pod, container(pod).tailingLines(lines).watchLog());
        } catch (KubernetesClientException e) {
            throw translate(e, pod);
        }
    }

    private ContainerResource container(PodRef pod) {
        // don't wait for the pod to become ready: a crashing app's log is the interesting one
        return client.pods().inNamespace(manifests.namespace()).withName(pod.name())
                .inContainer(KubeManifests.CONTAINER).withReadyWaitTimeout(0);
    }

    PodRef pickPod(String app, boolean preferCrashed) {
        List<Pod> pods;
        try {
            pods = client.pods().inNamespace(manifests.namespace()).withLabel(KubeManifests.APP_LABEL, app)
                    .list().getItems();
        } catch (KubernetesClientException e) {
            throw unreachable(e);
        }
        Pod pod = choose(pods, preferCrashed);
        if (pod == null) {
            throw new NoPodException(app);
        }
        String build = pod.getMetadata().getLabels() == null ? null
                : pod.getMetadata().getLabels().get(KubeManifests.BUILD_LABEL);
        Long buildId = null;
        if (build != null && build.chars().allMatch(Character::isDigit)) {
            buildId = Long.valueOf(build);
        }
        return new PodRef(pod.getMetadata().getName(), buildId);
    }

    /** Pure: the pod to read the log from, or null. */
    static Pod choose(List<Pod> pods, boolean preferCrashed) {
        Comparator<Pod> order = Comparator
                .comparing((Pod p) -> p.getMetadata().getDeletionTimestamp() != null) // live first
                .thenComparing(p -> !(preferCrashed && PodDiagnostics.hasCrashed(p)))
                .thenComparing(p -> !isReady(p))
                .thenComparing(RuntimeStatusService::createdAt, Comparator.nullsLast(Comparator.reverseOrder()));
        return pods.stream().min(order).orElse(null);
    }

    private static boolean isReady(Pod p) {
        return p.getStatus() != null && p.getStatus().getContainerStatuses() != null
                && p.getStatus().getContainerStatuses().stream()
                        .anyMatch(c -> KubeManifests.CONTAINER.equals(c.getName()) && Boolean.TRUE.equals(c.getReady()));
    }

    /**
     * 400 from the log endpoint = no log to show yet (container still being created, no
     * previous run, ...); 404 = the pod went away meanwhile; anything else = API trouble.
     */
    private RuntimeException translate(KubernetesClientException e, PodRef pod) {
        String msg = e.getStatus() != null && e.getStatus().getMessage() != null ? e.getStatus().getMessage()
                : RuntimeStatusService.rootMessage(e);
        if (e.getCode() == 400) {
            return new PodLogUnavailableException(msg, e);
        }
        if (e.getCode() == 404) {
            return new PodLogUnavailableException("pod " + pod.name() + " is gone; try again", e);
        }
        return unreachable(e);
    }

    private KubernetesUnreachableException unreachable(KubernetesClientException e) {
        return new KubernetesUnreachableException(RuntimeStatusService.unreachableMessage(client, e), e);
    }
}
