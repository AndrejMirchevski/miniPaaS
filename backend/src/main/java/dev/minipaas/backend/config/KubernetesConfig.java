package dev.minipaas.backend.config;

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

    @Bean(destroyMethod = "close")
    public KubernetesClient kubernetesClient() {
        return new KubernetesClientBuilder().build();
    }
}
