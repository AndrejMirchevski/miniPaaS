package dev.minipaas.backend.build.log;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
class BuildLogTest {

    @TempDir
    Path dir;

    private BuildLog newLog(long maxBytes) throws Exception {
        return new BuildLog(1, dir.resolve("builds/1.log"), maxBytes);
    }

    @Test
    void writesEveryLineToTheFileImmediately() throws Exception {
        BuildLog log = newLog(BuildLog.DEFAULT_MAX_BYTES);
        log.append("one");
        log.append("zwei – ü");
        assertThat(Files.readAllLines(dir.resolve("builds/1.log"))).containsExactly("one", "zwei – ü");
    }

    @Test
    void lateSubscriberGetsReplayThenLiveLinesThenClose() throws Exception {
        BuildLog log = newLog(BuildLog.DEFAULT_MAX_BYTES);
        log.append("a");
        log.append("b");
        RecordingListener l = new RecordingListener();
        log.subscribe(l);
        assertThat(l.lines).containsExactly("a", "b");
        log.append("c");
        assertThat(l.lines).containsExactly("a", "b", "c");
        assertThat(l.isClosed()).isFalse();
        log.close();
        assertThat(l.isClosed()).isTrue();
        log.append("ignored after close");
        assertThat(l.lines).containsExactly("a", "b", "c");
    }

    @Test
    void subscribingAfterCloseReplaysAndClosesImmediately() throws Exception {
        BuildLog log = newLog(BuildLog.DEFAULT_MAX_BYTES);
        log.append("done");
        log.close();
        RecordingListener l = new RecordingListener();
        log.subscribe(l);
        assertThat(l.lines).containsExactly("done");
        assertThat(l.isClosed()).isTrue();
    }

    @Test
    void failingListenerIsRemovedAndOthersContinue() throws Exception {
        BuildLog log = newLog(BuildLog.DEFAULT_MAX_BYTES);
        RecordingListener good = new RecordingListener();
        BuildLogListener broken = new BuildLogListener() {
            @Override
            public void onLine(String line) {
                throw new IllegalStateException("client disconnected");
            }

            @Override
            public void onClose() {
            }
        };
        log.subscribe(broken);
        log.subscribe(good);
        log.append("x");
        log.append("y");
        assertThat(good.lines).containsExactly("x", "y");
    }

    @Test
    void unsubscribedListenerGetsNothingMore() throws Exception {
        BuildLog log = newLog(BuildLog.DEFAULT_MAX_BYTES);
        RecordingListener l = new RecordingListener();
        log.subscribe(l);
        log.append("1");
        log.unsubscribe(l);
        log.append("2");
        log.close();
        assertThat(l.lines).containsExactly("1");
        assertThat(l.isClosed()).isFalse();
    }

    @Test
    void truncatesAtSizeLimitWithMarker() throws Exception {
        BuildLog log = newLog(3 * 1024 * 1024);
        String line = "x".repeat(1023); // 1 KiB with newline
        for (int i = 0; i < 4000; i++) {
            log.append(line);
        }
        List<String> lines = Files.readAllLines(dir.resolve("builds/1.log"));
        assertThat(lines).hasSize(3 * 1024 + 1);
        assertThat(lines.getLast()).isEqualTo("[minipaas] log truncated: more than 3 MB of output");
    }

    @Test
    void subscriberJoiningDuringHeavyWritingSeesEveryLineExactlyOnceInOrder() throws Exception {
        BuildLog log = newLog(BuildLog.DEFAULT_MAX_BYTES);
        int n = 20_000;
        Thread writer = Thread.ofPlatform().start(() -> {
            for (int i = 0; i < n; i++) {
                log.append(Integer.toString(i));
            }
        });
        while (Files.size(dir.resolve("builds/1.log")) < 1000) {
            Thread.onSpinWait();
        }
        RecordingListener l = new RecordingListener(); // joins mid-stream
        log.subscribe(l);
        writer.join();
        log.close();
        assertThat(l.lines).containsExactlyElementsOf(IntStream.range(0, n).mapToObj(Integer::toString).toList());
        assertThat(l.isClosed()).isTrue();
    }
}
