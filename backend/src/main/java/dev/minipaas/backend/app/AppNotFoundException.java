package dev.minipaas.backend.app;

public class AppNotFoundException extends RuntimeException {

    public AppNotFoundException(String name) {
        super("App '" + name + "' not found");
    }
}
