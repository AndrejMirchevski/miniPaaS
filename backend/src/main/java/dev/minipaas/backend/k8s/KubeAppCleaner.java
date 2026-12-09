package dev.minipaas.backend.k8s;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.api.model.StatusDetails;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Removes everything MiniPaaS created for an app on k3s: Ingress, Service and Deployment,
 * found by the labels {@code app.kubernetes.io/managed-by=minipaas} and
 * {@code minipaas.dev/app=<name>} (not by name, so nothing else is touched). Kubernetes' garbage
 * collector removes the ReplicaSets and pods in the background; the pods get their normal
 * graceful shutdown. The namespace stays (shared by all apps).
 */
@Component
public class KubeAppCleaner {

    private static final Logger log = LoggerFactory.getLogger(KubeAppCleaner.class);

    private final KubernetesClient client;
    private final KubeManifests manifests;

    public KubeAppCleaner(KubernetesClient client, KubeManifests manifests) {
        this.client = client;
        this.manifests = manifests;
    }

    /**
     * Deletes the app's objects; nothing to delete is fine.
     *
     * @return the deleted objects, e.g. {@code Ingress/demo}
     * @throws KubernetesUnreachableException the API server can't be reached or refused (then the
     *                                        app must not be forgotten: retry later)
     */
    public List<String> delete(String app) {
        String ns = manifests.namespace();
        Map<String, String> labels = KubeManifests.appLabels(app);
        List<StatusDetails> deleted = new ArrayList<>();
        try {
            // routing first, so no request reaches a pod that is going away
            deleted.addAll(client.network().v1().ingresses().inNamespace(ns).withLabels(labels)
                    .withPropagationPolicy(DeletionPropagation.BACKGROUND).delete());
            deleted.addAll(client.services().inNamespace(ns).withLabels(labels)
                    .withPropagationPolicy(DeletionPropagation.BACKGROUND).delete());
            deleted.addAll(client.apps().deployments().inNamespace(ns).withLabels(labels)
                    .withPropagationPolicy(DeletionPropagation.BACKGROUND).delete());
        } catch (KubernetesClientException e) {
            throw new KubernetesUnreachableException(RuntimeStatusService.unreachableMessage(client, e), e);
        }
        List<String> names = deleted.stream().map(d -> d.getKind() + "/" + d.getName()).toList();
        log.info("deleted from namespace {} for app '{}': {}", ns, app, names.isEmpty() ? "nothing" : names);
        return names;
    }
}
