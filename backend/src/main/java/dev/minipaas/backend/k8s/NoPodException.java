package dev.minipaas.backend.k8s;

/** The app has no pod (never deployed, or deleted); maps to 404. */
public class NoPodException extends RuntimeException {

    public NoPodException(String app) {
        super("App '" + app + "' has no pod: it isn't deployed");
    }
}
