package dev.minipaas.backend.k8s;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import dev.minipaas.backend.config.KubernetesConfig;
import dev.minipaas.backend.config.MinipaasProperties;

/**
 * Puts an app's image on k3s: applies its Deployment, Service and Ingress (server-side apply,
 * the same call creates and updates) and waits until the new pod is ready.
 *
 * <p>The wait fails early when the new pod can't start (image pull error, crash loop) and
 * otherwise after {@code minipaas.deploy-timeout}; the error names the pod state and the
 * latest warning events, and a crashed container's last log lines go to the build log.
 * Thread interruption (build cancelled) ends the wait with {@link InterruptedException};
 * the applied objects stay, and Kubernetes keeps the previous pod until a new one is ready.
 */
@Component
public class KubeDeployer {

    static final String FIELD_MANAGER = "minipaas";
    static final Duration DEFAULT_POLL = Duration.ofSeconds(1);
    static final int CRASH_LOG_LINES = 20;
    static final int MAX_EVENTS = 5;

    private final KubernetesClient client;
    private final KubeManifests manifests;
    private final Duration timeout;
    private final Duration poll;

    /** Uses the patient client: a short API server hiccup is retried instead of failing the deploy. */
    @Autowired
    public KubeDeployer(@Qualifier(KubernetesConfig.DEPLOY_CLIENT) KubernetesClient client, KubeManifests manifests,
            MinipaasProperties props) {
        this(client, manifests, props.deployTimeout(), DEFAULT_POLL);
    }

    KubeDeployer(KubernetesClient client, KubeManifests manifests, Duration timeout, Duration poll) {
        this.client = client;
        this.manifests = manifests;
        this.timeout = timeout;
        this.poll = poll;
    }

    /**
     * @param info receives progress lines for the build log
     * @throws DeploymentFailedException the objects were applied but the new pod never became ready
     * @throws KubernetesClientException the API server refused a request or can't be reached
     * @throws InterruptedException      the build was cancelled
     */
    public void deploy(String app, String image, int port, long buildId, Consumer<String> info)
            throws DeploymentFailedException, InterruptedException {
        String ns = manifests.namespace();
        call(() -> apply(manifests.namespaceObject()));
        boolean existed = call(() -> client.apps().deployments().inNamespace(ns).withName(app).get()) != null;

        info.accept((existed ? "Updating" : "Creating") + " Deployment, Service and Ingress '" + app
                + "' in namespace " + ns + " (image " + image + ", port " + port + ")");
        call(() -> apply(manifests.service(app, port)));
        call(() -> apply(manifests.ingress(app)));
        call(() -> apply(manifests.deployment(app, image, port, buildId)));

        info.accept("Waiting for the new pod to become ready (timeout " + timeout.toSeconds() + " s)");
        waitForRollout(app, port, buildId, existed, info);
    }

    private HasMetadata apply(HasMetadata object) {
        return client.resource(object).fieldManager(FIELD_MANAGER).forceConflicts().serverSideApply();
    }

    private void waitForRollout(String app, int port, long buildId, boolean existed, Consumer<String> info)
            throws DeploymentFailedException, InterruptedException {
        String ns = manifests.namespace();
        long deadline = System.nanoTime() + timeout.toNanos();
        String lastReport = null;
        while (true) {
            Deployment d = call(() -> client.apps().deployments().inNamespace(ns).withName(app).get());
            if (d == null) {
                throw new DeploymentFailedException("the Deployment '" + app + "' was deleted during the rollout");
            }
            RolloutStatus rollout = RolloutStatus.of(d);
            List<Pod> pods = newPods(app, buildId);
            String report = rollout.message() + " | " + PodDiagnostics.describeAll(pods);
            if (!report.equals(lastReport)) {
                info.accept(report);
                lastReport = report;
            }
            if (rollout.complete()) {
                return;
            }
            if (rollout.failed()) {
                throw failure(app, rollout.message(), pods, existed, info);
            }
            for (Pod pod : pods) {
                Optional<String> fatal = PodDiagnostics.fatalReason(pod);
                if (fatal.isPresent()) {
                    throw failure(app, fatal.get(), pods, existed, info);
                }
            }
            if (System.nanoTime() - deadline >= 0) {
                String reason = "not ready after " + timeout.toSeconds() + " s";
                if (pods.stream().anyMatch(p -> p.getStatus() != null && "Running".equals(p.getStatus().getPhase()))) {
                    reason += " (the readiness check connects to port " + port + ": does the app listen on it?)";
                }
                throw failure(app, reason, pods, existed, info);
            }
            Thread.sleep(poll.toMillis());
        }
    }

    private List<Pod> newPods(String app, long buildId) throws InterruptedException {
        return call(() -> client.pods().inNamespace(manifests.namespace())
                .withLabels(KubeManifests.podLabels(app, buildId)).list().getItems());
    }

    /** Logs everything known about the failed pods and builds the user-facing message. */
    private DeploymentFailedException failure(String app, String reason, List<Pod> pods, boolean existed,
            Consumer<String> info) throws InterruptedException {
        info.accept("Rollout failed: " + reason);
        String lastWarning = null;
        for (Pod pod : pods) {
            String name = pod.getMetadata().getName();
            info.accept(PodDiagnostics.describe(pod));
            for (Event e : warningEvents(name)) {
                String line = "event " + e.getReason() + ": " + e.getMessage();
                info.accept("  " + line);
                lastWarning = line;
            }
            if (PodDiagnostics.hasCrashed(pod)) {
                crashLog(name).ifPresent(log -> {
                    info.accept("  last " + CRASH_LOG_LINES + " log lines of the crashed container:");
                    log.lines().forEach(l -> info.accept("  | " + l));
                });
            }
        }
        StringBuilder msg = new StringBuilder("'").append(app).append("' did not become ready: ").append(reason)
                .append(". ").append(PodDiagnostics.describeAll(pods));
        if (lastWarning != null) {
            msg.append("; last ").append(lastWarning);
        }
        if (existed) {
            msg.append(". The previous version, if it was running, keeps serving.");
        }
        return new DeploymentFailedException(msg.toString());
    }

    /** Best effort: the newest warning events of a pod, oldest first. */
    private List<Event> warningEvents(String podName) throws InterruptedException {
        try {
            List<Event> events = call(() -> client.v1().events().inNamespace(manifests.namespace())
                    .withField("involvedObject.name", podName).list().getItems());
            List<Event> warnings = events.stream()
                    .filter(e -> "Warning".equals(e.getType()))
                    .sorted(Comparator.comparing(KubeDeployer::eventTime))
                    .toList();
            return warnings.subList(Math.max(0, warnings.size() - MAX_EVENTS), warnings.size());
        } catch (KubernetesClientException e) {
            return List.of();
        }
    }

    private static String eventTime(Event e) {
        if (e.getLastTimestamp() != null) {
            return e.getLastTimestamp();
        }
        if (e.getEventTime() != null && e.getEventTime().getTime() != null) {
            return e.getEventTime().getTime();
        }
        return "";
    }

    /** Best effort: the last lines the crashed container printed before it exited. */
    private Optional<String> crashLog(String podName) throws InterruptedException {
        try {
            String log = call(() -> client.pods().inNamespace(manifests.namespace()).withName(podName)
                    .inContainer(KubeManifests.CONTAINER).terminated().tailingLines(CRASH_LOG_LINES).getLog());
            return log == null || log.isBlank() ? Optional.empty() : Optional.of(log);
        } catch (KubernetesClientException e) {
            return Optional.empty();
        }
    }

    /** Runs a client call; a call cut short by a thread interrupt becomes InterruptedException. */
    private static <T> T call(Supplier<T> op) throws InterruptedException {
        try {
            return op.get();
        } catch (KubernetesClientException e) {
            if (Thread.interrupted() || causedByInterrupt(e)) {
                throw new InterruptedException("deploy cancelled");
            }
            throw e;
        }
    }

    private static boolean causedByInterrupt(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof InterruptedException) {
                return true;
            }
        }
        return false;
    }
}
