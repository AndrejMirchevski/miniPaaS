package dev.minipaas.backend.build;

public class BuildNotFoundException extends RuntimeException {

    public BuildNotFoundException(long id) {
        super("Build " + id + " not found");
    }
}
