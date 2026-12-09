package dev.minipaas.backend.k8s;

import java.util.LinkedHashMap;
import java.util.Map;

import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.Ingress;
import io.fabric8.kubernetes.api.model.networking.v1.IngressBuilder;

import org.springframework.stereotype.Component;

import dev.minipaas.backend.config.MinipaasProperties;

/**
 * The Kubernetes objects of one app, all named after it: Deployment (1 replica), Service
 * (port 80 → app port) and Ingress ({@code <app>.<domain>} via Traefik). Pure: builds objects,
 * never talks to the cluster.
 */
@Component
public class KubeManifests {

    public static final String MANAGED_BY_LABEL = "app.kubernetes.io/managed-by";
    public static final String MANAGED_BY = "minipaas";
    /** Selects everything that belongs to an app (Service selector, delete, pod queries). */
    public static final String APP_LABEL = "minipaas.dev/app";
    /** On pods only: the build whose image they run, so a rollout can watch exactly its pods. */
    public static final String BUILD_LABEL = "minipaas.dev/build";
    /** Container name inside every app pod. */
    public static final String CONTAINER = "app";
    public static final String INGRESS_CLASS = "traefik";
    public static final int SERVICE_PORT = 80;
    /**
     * A stopping pod keeps running this long before it gets SIGTERM, so Traefik has dropped
     * it from its endpoints first. Without it a rolling update shows a few 502/504 responses.
     */
    public static final long PRE_STOP_SLEEP_SECONDS = 5;

    private final MinipaasProperties props;

    public KubeManifests(MinipaasProperties props) {
        this.props = props;
    }

    public String namespace() {
        return props.namespace();
    }

    /** Host name routed to the app, e.g. {@code demo.localhost}. */
    public String host(String app) {
        return app + "." + props.domain();
    }

    /** Labels on every object of an app. */
    public static Map<String, String> appLabels(String app) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(MANAGED_BY_LABEL, MANAGED_BY);
        labels.put(APP_LABEL, app);
        return labels;
    }

    /** Labels of the pods started for one build. */
    public static Map<String, String> podLabels(String app, long buildId) {
        Map<String, String> labels = appLabels(app);
        labels.put(BUILD_LABEL, Long.toString(buildId));
        return labels;
    }

    public Namespace namespaceObject() {
        return new NamespaceBuilder()
                .withNewMetadata().withName(props.namespace()).addToLabels(MANAGED_BY_LABEL, MANAGED_BY).endMetadata()
                .build();
    }

    /**
     * A new image tag per build changes the pod template, so every deploy is a rolling update:
     * the new pod must pass its readiness probe (TCP connect to the app port) before the old
     * one is stopped, and the old one is only stopped after {@link #PRE_STOP_SLEEP_SECONDS}.
     */
    public Deployment deployment(String app, String image, int port, long buildId) {
        return new DeploymentBuilder()
                .withNewMetadata()
                    .withName(app).withNamespace(props.namespace()).withLabels(appLabels(app))
                .endMetadata()
                .withNewSpec()
                    .withReplicas(1)
                    .withRevisionHistoryLimit(3)
                    .withNewSelector().addToMatchLabels(APP_LABEL, app).endSelector()
                    .withNewTemplate()
                        .withNewMetadata().withLabels(podLabels(app, buildId)).endMetadata()
                        .withNewSpec()
                            .addNewContainer()
                                .withName(CONTAINER)
                                .withImage(image)
                                .withImagePullPolicy("IfNotPresent")
                                .addNewPort().withName("http").withContainerPort(port).withProtocol("TCP").endPort()
                                .withNewReadinessProbe()
                                    .withNewTcpSocket().withPort(new IntOrString(port)).endTcpSocket()
                                    .withInitialDelaySeconds(1)
                                    .withPeriodSeconds(2)
                                    .withFailureThreshold(3)
                                .endReadinessProbe()
                                // native sleep hook: works in images without a shell or sleep binary
                                .withNewLifecycle()
                                    .withNewPreStop().withNewSleep(PRE_STOP_SLEEP_SECONDS).endPreStop()
                                .endLifecycle()
                            .endContainer()
                        .endSpec()
                    .endTemplate()
                .endSpec()
                .build();
    }

    public Service service(String app, int port) {
        return new ServiceBuilder()
                .withNewMetadata()
                    .withName(app).withNamespace(props.namespace()).withLabels(appLabels(app))
                .endMetadata()
                .withNewSpec()
                    .withType("ClusterIP")
                    .addToSelector(APP_LABEL, app)
                    .addNewPort()
                        .withName("http").withProtocol("TCP")
                        .withPort(SERVICE_PORT).withTargetPort(new IntOrString(port))
                    .endPort()
                .endSpec()
                .build();
    }

    public Ingress ingress(String app) {
        return new IngressBuilder()
                .withNewMetadata()
                    .withName(app).withNamespace(props.namespace()).withLabels(appLabels(app))
                .endMetadata()
                .withNewSpec()
                    .withIngressClassName(INGRESS_CLASS)
                    .addNewRule()
                        .withHost(host(app))
                        .withNewHttp()
                            .addNewPath()
                                .withPath("/").withPathType("Prefix")
                                .withNewBackend()
                                    .withNewService()
                                        .withName(app)
                                        .withNewPort().withNumber(SERVICE_PORT).endPort()
                                    .endService()
                                .endBackend()
                            .endPath()
                        .endHttp()
                    .endRule()
                .endSpec()
                .build();
    }
}
