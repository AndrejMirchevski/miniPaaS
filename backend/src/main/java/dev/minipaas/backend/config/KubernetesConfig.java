package dev.minipaas.backend.config;

import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * The Kubernetes clients for k3s. Both read {@code ~/.kube/config} (or {@code $KUBECONFIG}) and use
 * the JDK HTTP client (see pom.xml). Creating them doesn't connect, so the backend starts even
 * while k3s is down; deploys then fail with a clear message.
 *
 * <ul>
 * <li>{@link #kubernetesClient()} (primary, fast): status, pod logs, delete. fabric8 retries a
 * failed request 10 times with exponential backoff (~20 s) by default; with k3s down, the app list
 * would hang that long. Here: one retry.</li>
 * <li>{@link #deployKubernetesClient()} ({@value #DEPLOY_CLIENT}): only the deploy path
 * ({@code KubeDeployer}), which runs in the background build worker. It rides out a short API
 * server hiccup (e.g. a k3s restart) instead of failing the deploy: about 30 s of retries.</li>
 * </ul>
 */
@Configuration
public class KubernetesConfig {

    public static final String DEPLOY_CLIENT = "deployKubernetesClient";

    static final int CONNECT_TIMEOUT_MS = 3_000;

    static final int RETRIES = 1;

    /** Waits 1 + 2 + 4 + 8 + 16 s between the attempts (fabric8 doubles the interval). */
    static final int DEPLOY_RETRIES = 5;
    static final int DEPLOY_RETRY_INTERVAL_MS = 1_000;

    @Bean(destroyMethod = "close")
    @Primary
    public KubernetesClient kubernetesClient() {
        return create(RETRIES, Config.DEFAULT_REQUEST_RETRY_BACKOFFINTERVAL);
    }

    @Bean(name = DEPLOY_CLIENT, destroyMethod = "close")
    public KubernetesClient deployKubernetesClient() {
        return create(DEPLOY_RETRIES, DEPLOY_RETRY_INTERVAL_MS);
    }

    private static KubernetesClient create(int retries, int retryIntervalMs) {
        return new KubernetesClientBuilder()
                .withConfig(withRetries(Config.autoConfigure(null), retries, retryIntervalMs)).build();
    }

    static Config withRetries(Config config, int retries, int retryIntervalMs) {
        config.setRequestRetryBackoffLimit(retries);
        config.setRequestRetryBackoffInterval(retryIntervalMs);
        config.setConnectionTimeout(CONNECT_TIMEOUT_MS);
        return config;
    }
}
