package dev.minipaas.backend.build.log;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BuildLogHubTest {

    @TempDir
    Path dir;

    BuildLogHub hub;

    @BeforeEach
    void setUp() {
        hub = new BuildLogHub(dir, BuildLog.DEFAULT_MAX_BYTES);
    }

    @Test
    void liveBuildCanBeFollowedAndFinishedBuildReplayed() {
        BuildLog log = hub.open(7);
        log.append("cloning");
        RecordingListener live = new RecordingListener();
        hub.subscribe(7, live);
        log.append("building");
        assertThat(hub.isLive(7)).isTrue();

        hub.close(7);
        assertThat(hub.isLive(7)).isFalse();
        assertThat(live.lines).containsExactly("cloning", "building");
        assertThat(live.isClosed()).isTrue();

        RecordingListener later = new RecordingListener();
        hub.subscribe(7, later);
        assertThat(later.lines).containsExactly("cloning", "building");
        assertThat(later.isClosed()).isTrue();
        assertThat(hub.lines(7)).containsExactly("cloning", "building");
        assertThat(Files.exists(dir.resolve("7.log"))).isTrue();
    }

    @Test
    void unknownBuildHasNoLog() {
        assertThatThrownBy(() -> hub.subscribe(99, new RecordingListener()))
                .isInstanceOf(NoSuchBuildLogException.class);
        assertThatThrownBy(() -> hub.lines(99)).isInstanceOf(NoSuchBuildLogException.class);
    }

    @Test
    void cannotOpenTheSameBuildTwice() {
        hub.open(1);
        assertThatThrownBy(() -> hub.open(1)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void reopeningAfterRestartStartsAFreshFile() {
        hub.open(3).append("old run");
        hub.close(3);
        hub.open(3).append("new run");
        assertThat(hub.lines(3)).containsExactly("new run");
    }

    @Test
    void queuedBuildIgnoresALeftoverFileWithTheSameIdAndWaitsForTheRealLog() throws Exception {
        Files.writeString(dir.resolve("5.log"), "stale line from a reset database\n");
        RecordingListener l = new RecordingListener();
        hub.subscribeOrAwait(5, false, l);
        assertThat(l.lines).isEmpty();
        assertThat(hub.subscriberCount(5)).isEqualTo(1);

        BuildLog log = hub.open(5); // the worker starts the build
        log.append("fresh");
        hub.close(5);
        assertThat(l.lines).containsExactly("fresh");
        assertThat(l.isClosed()).isTrue();
    }

    @Test
    void buildClosedByThisProcessIsReplayedEvenIfTheCallerSawItQueued() {
        hub.open(6).append("quick build");
        hub.close(6); // finished between the caller's DB read and its subscribe
        RecordingListener l = new RecordingListener();
        hub.subscribeOrAwait(6, false, l);
        assertThat(l.lines).containsExactly("quick build");
        assertThat(l.isClosed()).isTrue();
    }

    @Test
    void finishedBuildWithoutLogJustCloses() {
        RecordingListener l = new RecordingListener();
        hub.subscribeOrAwait(7, true, l);
        assertThat(l.lines).isEmpty();
        assertThat(l.isClosed()).isTrue();
    }

    @Test
    void waitingListenerCanUnsubscribe() {
        RecordingListener l = new RecordingListener();
        hub.subscribeOrAwait(8, false, l);
        hub.unsubscribe(8, l);
        assertThat(hub.subscriberCount(8)).isZero();
        hub.open(8).append("x");
        assertThat(l.lines).isEmpty();
    }

    @Test
    void closeOfUnknownBuildIsANoOp() {
        hub.close(42);
        assertThat(hub.isLive(42)).isFalse();
    }
}
