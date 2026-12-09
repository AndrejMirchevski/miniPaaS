package dev.minipaas.backend.k8s;

/** The Kubernetes API couldn't be asked; maps to 503. */
public class KubernetesUnreachableException extends RuntimeException {

    public KubernetesUnreachableException(String message, Throwable cause) {
        super(message, cause);
    }
}
