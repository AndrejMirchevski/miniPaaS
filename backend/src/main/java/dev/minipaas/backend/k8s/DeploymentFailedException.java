package dev.minipaas.backend.k8s;

/** The app was applied but didn't become ready; the message is meant for the user. */
public class DeploymentFailedException extends Exception {

    public DeploymentFailedException(String message) {
        super(message);
    }
}
