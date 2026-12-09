package dev.minipaas.backend.config;

import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The Kubernetes client for k3s. Reads {@code ~/.kube/config} (or {@code $KUBECONFIG}) and uses
 * the JDK HTTP client (see pom.xml). Creating it doesn't connect, so the backend starts even
 * while k3s is down; deploys then fail with a clear message.
 */
@Configuration
public class KubernetesConfig {

    /**
     * fabric8 retries a failed request 10 times with exponential backoff (~20 s); with k3s down,
     * the app list would hang that long. The cluster is local: one retry is plenty.
     */
    static final int RETRIES = 1;
    static final int CONNECT_TIMEOUT_MS = 3_000;

    @Bean(destroyMethod = "close")
    public KubernetesClient kubernetesClient() {
        Config config = Config.autoConfigure(null);
        config.setRequestRetryBackoffLimit(RETRIES);
        config.setConnectionTimeout(CONNECT_TIMEOUT_MS);
        return new KubernetesClientBuilder().withConfig(config).build();
    }
}
