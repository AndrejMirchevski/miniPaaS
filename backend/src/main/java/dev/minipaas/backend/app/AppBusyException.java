package dev.minipaas.backend.app;

public class AppBusyException extends RuntimeException {

    public AppBusyException(String name) {
        super("App '" + name + "' has a build queued or running; try again when it has finished");
    }
}
