package dev.minipaas.backend.build;

import java.time.Instant;

/** Lets tests outside this package put a build into any state. */
public final class BuildTestAccess {

    private BuildTestAccess() {
    }

    public static Build withStatus(Build build, BuildStatus status) {
        switch (status) {
            case QUEUED -> { }
            case RUNNING -> build.start(Instant.EPOCH);
            default -> {
                build.start(Instant.EPOCH);
                build.finish(status, null, null, null, Instant.EPOCH);
            }
        }
        return build;
    }
}
