package dev.minipaas.backend.k8s;

/** The pod exists, but has no log to show yet (e.g. its container is still being created); maps to 409. */
public class PodLogUnavailableException extends RuntimeException {

    public PodLogUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
