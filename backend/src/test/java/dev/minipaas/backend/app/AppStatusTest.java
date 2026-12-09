package dev.minipaas.backend.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.minipaas.backend.build.Build;
import dev.minipaas.backend.build.BuildTestAccess;
import dev.minipaas.backend.build.BuildStatus;
import dev.minipaas.backend.k8s.AppRuntime;
import dev.minipaas.backend.k8s.RuntimeState;

class AppStatusTest {

    private static Optional<Build> latest(String status) {
        if (status.equals("NONE")) {
            return Optional.empty();
        }
        App app = new App("demo", "file:///x", ".", 8080, Instant.EPOCH);
        return Optional.of(BuildTestAccess.withStatus(new Build(app, Instant.EPOCH), BuildStatus.valueOf(status)));
    }

    private static AppRuntime runtime(String state) {
        return new AppRuntime(RuntimeState.valueOf(state), null, 0, 1, List.of(), null);
    }

    @ParameterizedTest(name = "build {0} + k3s {1} → {2}")
    @CsvSource({
            "NONE,      NOT_DEPLOYED, NOT_DEPLOYED",
            "QUEUED,    RUNNING,      BUILDING",
            "RUNNING,   UNREACHABLE,  BUILDING",
            "SUCCEEDED, UNREACHABLE,  UNKNOWN",
            "SUCCEEDED, RUNNING,      RUNNING",
            "FAILED,    RUNNING,      RUNNING",   // the previous version still serves
            "FAILED,    STARTING,     FAILED",    // failed deploy, pod never got ready
            "FAILED,    DOWN,         FAILED",
            "FAILED,    NOT_DEPLOYED, FAILED",
            "SUCCEEDED, STARTING,     STARTING",
            "SUCCEEDED, DOWN,         DOWN",      // crashed after a good deploy
            "SUCCEEDED, NOT_DEPLOYED, NOT_DEPLOYED", // deleted with kubectl
            "CANCELLED, NOT_DEPLOYED, NOT_DEPLOYED",
            "CANCELLED, RUNNING,      RUNNING",
    })
    void mergesBuildAndRuntime(String build, String k3s, AppStatus expected) {
        assertThat(AppService.status(latest(build), runtime(k3s))).isEqualTo(expected);
    }
}
