package dev.minipaas.backend.build;

/** The build has already finished; maps to 409. */
public class BuildNotCancellableException extends RuntimeException {

    public BuildNotCancellableException(long id, BuildStatus status) {
        super("Build " + id + " has already finished (" + status + ")");
    }
}
