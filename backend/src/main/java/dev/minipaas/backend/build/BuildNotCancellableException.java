package dev.minipaas.backend.build;

/** The build can't be cancelled (any more); maps to 409. */
public class BuildNotCancellableException extends RuntimeException {

    private BuildNotCancellableException(String message) {
        super(message);
    }

    static BuildNotCancellableException finished(long id, BuildStatus status) {
        return new BuildNotCancellableException("Build " + id + " has already finished (" + status + ")");
    }

    static BuildNotCancellableException deploying(long id) {
        return new BuildNotCancellableException("Build " + id + " can no longer be cancelled: the DEPLOY step has "
                + "started and k3s is rolling out the new version. Wait for the build to finish.");
    }
}
