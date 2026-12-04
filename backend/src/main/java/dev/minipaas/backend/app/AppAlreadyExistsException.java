package dev.minipaas.backend.app;

public class AppAlreadyExistsException extends RuntimeException {

    public AppAlreadyExistsException(String name) {
        super("App '" + name + "' already exists");
    }
}
