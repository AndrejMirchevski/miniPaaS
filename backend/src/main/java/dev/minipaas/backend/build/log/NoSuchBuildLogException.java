package dev.minipaas.backend.build.log;

public class NoSuchBuildLogException extends RuntimeException {

    public NoSuchBuildLogException(long buildId) {
        super("No log for build " + buildId);
    }
}
