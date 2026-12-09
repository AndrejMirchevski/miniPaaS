package dev.minipaas.backend.k8s;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Reads the apps' Deployments and pods from k3s. Never throws for an unreachable cluster:
 * the result is then {@link RuntimeState#UNREACHABLE}, so the app list still works.
 */
@Service
public class RuntimeStatusService {

    private static final Logger log = LoggerFactory.getLogger(RuntimeStatusService.class);

    private final KubernetesClient client;
    private final KubeManifests manifests;

    public RuntimeStatusService(KubernetesClient client, KubeManifests manifests) {
        this.client = client;
        this.manifests = manifests;
    }

    public AppRuntime status(String app) {
        try {
            Deployment d = client.apps().deployments().inNamespace(manifests.namespace()).withName(app).get();
            if (d == null) {
                return AppRuntime.notDeployed();
            }
            List<Pod> pods = client.pods().inNamespace(manifests.namespace())
                    .withLabel(KubeManifests.APP_LABEL, app).list().getItems();
            return evaluate(d, pods);
        } catch (KubernetesClientException e) {
            return AppRuntime.unreachable(unreachableMessage(client, e));
        }
    }

    /** All apps with two API calls; apps missing from the map have no Deployment. */
    public Map<String, AppRuntime> statusOfAll() throws KubernetesUnreachableException {
        String ns = manifests.namespace();
        try {
            List<Deployment> deployments = client.apps().deployments().inNamespace(ns)
                    .withLabel(KubeManifests.MANAGED_BY_LABEL, KubeManifests.MANAGED_BY).list().getItems();
            Map<String, List<Pod>> podsByApp = new HashMap<>();
            for (Pod p : client.pods().inNamespace(ns)
                    .withLabel(KubeManifests.MANAGED_BY_LABEL, KubeManifests.MANAGED_BY).list().getItems()) {
                String app = p.getMetadata().getLabels().get(KubeManifests.APP_LABEL);
                if (app != null) {
                    podsByApp.computeIfAbsent(app, k -> new ArrayList<>()).add(p);
                }
            }
            Map<String, AppRuntime> result = new HashMap<>();
            for (Deployment d : deployments) {
                String app = d.getMetadata().getName();
                result.put(app, evaluate(d, podsByApp.getOrDefault(app, List.of())));
            }
            return result;
        } catch (KubernetesClientException e) {
            throw new KubernetesUnreachableException(unreachableMessage(client, e), e);
        }
    }

    /** e.g. "Kubernetes API at https://127.0.0.1:6443/ not reachable: connection failed (ConnectException)". */
    static String unreachableMessage(KubernetesClient client, KubernetesClientException e) {
        log.debug("Kubernetes API not reachable", e);
        String detail = e.getStatus() != null && e.getStatus().getMessage() != null ? e.getStatus().getMessage()
                : rootMessage(e);
        return "Kubernetes API at " + client.getConfiguration().getMasterUrl() + " not reachable: " + detail;
    }

    /** Pure: the app's state from its Deployment and pods. */
    static AppRuntime evaluate(Deployment d, List<Pod> pods) {
        int desired = d.getSpec() == null || d.getSpec().getReplicas() == null ? 1 : d.getSpec().getReplicas();
        int ready = d.getStatus() == null || d.getStatus().getReadyReplicas() == null ? 0
                : d.getStatus().getReadyReplicas();
        String image = d.getSpec() == null ? null : d.getSpec().getTemplate().getSpec().getContainers().stream()
                .filter(c -> KubeManifests.CONTAINER.equals(c.getName())).findFirst()
                .map(c -> c.getImage()).orElse(null);

        List<Pod> sorted = pods.stream()
                .sorted(Comparator.comparing((Pod p) -> createdAt(p), Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
        List<AppRuntime.PodInfo> infos = sorted.stream().map(RuntimeStatusService::info).toList();
        List<Pod> live = sorted.stream().filter(p -> p.getMetadata().getDeletionTimestamp() == null).toList();
        String podText = PodDiagnostics.describeAll(live);

        if (ready > 0) {
            return new AppRuntime(RuntimeState.RUNNING, image, ready, desired, infos, null);
        }
        if (desired == 0) {
            return new AppRuntime(RuntimeState.DOWN, image, ready, desired, infos, "scaled to 0 replicas");
        }
        RolloutStatus rollout = RolloutStatus.of(d);
        boolean broken = rollout.failed() || live.stream().anyMatch(p -> PodDiagnostics.fatalReason(p).isPresent()
                || PodDiagnostics.hasCrashed(p)
                || "Failed".equals(phase(p)) || "Succeeded".equals(phase(p)));
        if (broken) {
            String msg = rollout.failed() ? rollout.message() + "; " + podText : podText;
            return new AppRuntime(RuntimeState.DOWN, image, ready, desired, infos, msg);
        }
        return new AppRuntime(RuntimeState.STARTING, image, ready, desired, infos, podText);
    }

    private static AppRuntime.PodInfo info(Pod p) {
        Optional<ContainerStatus> c = p.getStatus() == null || p.getStatus().getContainerStatuses() == null
                ? Optional.empty()
                : p.getStatus().getContainerStatuses().stream()
                        .filter(s -> KubeManifests.CONTAINER.equals(s.getName())).findFirst();
        String reason = c.map(s -> s.getState() == null ? null
                : s.getState().getWaiting() != null ? s.getState().getWaiting().getReason()
                : s.getState().getTerminated() != null ? s.getState().getTerminated().getReason() : null)
                .orElse(null);
        String build = p.getMetadata().getLabels() == null ? null
                : p.getMetadata().getLabels().get(KubeManifests.BUILD_LABEL);
        return new AppRuntime.PodInfo(p.getMetadata().getName(), parseLong(build), phase(p),
                c.map(s -> Boolean.TRUE.equals(s.getReady())).orElse(false),
                c.map(s -> s.getRestartCount() == null ? 0 : s.getRestartCount()).orElse(0),
                reason, p.getMetadata().getDeletionTimestamp() != null, createdAt(p));
    }

    static Instant createdAt(Pod p) {
        String ts = p.getMetadata().getCreationTimestamp();
        return ts == null ? null : Instant.parse(ts);
    }

    private static String phase(Pod p) {
        return p.getStatus() == null || p.getStatus().getPhase() == null ? "Pending" : p.getStatus().getPhase();
    }

    private static Long parseLong(String s) {
        try {
            return s == null ? null : Long.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static String rootMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        if (root instanceof java.net.ConnectException || root instanceof java.nio.channels.ClosedChannelException) {
            return "connection failed (" + root.getClass().getSimpleName() + ")";
        }
        return root.getMessage() != null ? root.getMessage() : root.toString();
    }
}
