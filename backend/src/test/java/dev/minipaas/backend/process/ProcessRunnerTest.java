package dev.minipaas.backend.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
class ProcessRunnerTest {

    private final ProcessRunner runner = new ProcessRunner();
    private final List<String> lines = new CopyOnWriteArrayList<>();

    private static Command sh(Duration timeout, String script) {
        return Command.of(timeout, "sh", "-c", script);
    }

    @Test
    void streamsStdoutAndStderrLineByLineInOrder() throws Exception {
        runner.run(sh(Duration.ofSeconds(10), "echo one; echo two >&2; printf 'three'"), lines::add);
        assertThat(lines).containsExactly("one", "two", "three");
    }

    @Test
    void deliversLinesWhileTheProcessIsStillRunning() throws Exception {
        AtomicReference<Long> firstLineAt = new AtomicReference<>();
        long start = System.nanoTime();
        runner.run(sh(Duration.ofSeconds(10), "echo early; sleep 1; echo late"),
                line -> firstLineAt.compareAndSet(null, System.nanoTime()));
        assertThat(Duration.ofNanos(firstLineAt.get() - start)).isLessThan(Duration.ofMillis(800));
    }

    @Test
    void usesWorkingDirectoryAndExtraEnvironment(@TempDir Path dir) throws Exception {
        runner.run(sh(Duration.ofSeconds(10), "pwd; echo \"$GREETING\"").inDir(dir)
                .withEnv(Map.of("GREETING", "hello")), lines::add);
        assertThat(lines).containsExactly(dir.toRealPath().toString(), "hello");
    }

    @Test
    void passesArgumentsWithoutAShell() throws Exception {
        // a shell would expand $HOME and split on spaces; ProcessBuilder passes them through verbatim
        runner.run(Command.of(Duration.ofSeconds(10), "printf", "%s|%s\n", "$HOME", "a b; rm -rf /"), lines::add);
        assertThat(lines).containsExactly("$HOME|a b; rm -rf /");
    }

    @Test
    void nonZeroExitThrowsWithExitCode() {
        assertThatThrownBy(() -> runner.run(sh(Duration.ofSeconds(10), "echo failing; exit 3"), lines::add))
                .isInstanceOfSatisfying(CommandFailedException.class, e -> {
                    assertThat(e.exitCode()).isEqualTo(3);
                    assertThat(e.timedOut()).isFalse();
                    assertThat(e.getMessage()).isEqualTo("'sh' exited with code 3");
                });
        assertThat(lines).containsExactly("failing");
    }

    @Test
    void missingExecutableThrows() {
        assertThatThrownBy(() -> runner.run(Command.of(Duration.ofSeconds(5), "no-such-binary-xyz"), lines::add))
                .isInstanceOfSatisfying(CommandFailedException.class, e -> {
                    assertThat(e.exitCode()).isEqualTo(-1);
                    assertThat(e.getMessage()).startsWith("'no-such-binary-xyz' could not be started");
                });
    }

    @Test
    void timeoutKillsTheProcessTree() throws Exception {
        long start = System.nanoTime();
        // the child 'sleep' must die too, not just the shell
        assertThatThrownBy(() -> runner.run(sh(Duration.ofMillis(500), "echo $$; sleep 60 & echo $!; wait"),
                lines::add))
                .isInstanceOfSatisfying(CommandFailedException.class, e -> assertThat(e.timedOut()).isTrue());
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(8));
        assertAllDead();
    }

    @Test
    void interruptKillsTheProcessTreeAndThrowsInterruptedException() throws Exception {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread t = Thread.ofPlatform().start(() -> {
            try {
                runner.run(sh(Duration.ofMinutes(5), "echo $$; sleep 60 & echo $!; wait"), lines::add);
            } catch (Throwable e) {
                thrown.set(e);
            }
        });
        while (lines.size() < 2) {
            Thread.sleep(20);
        }
        t.interrupt(); // = build cancelled
        t.join(Duration.ofSeconds(10));
        assertThat(t.isAlive()).isFalse();
        assertThat(thrown.get()).isInstanceOf(InterruptedException.class);
        assertAllDead();
    }

    @Test
    void truncatesVeryLongLines() throws Exception {
        runner.run(sh(Duration.ofSeconds(10), "head -c 20000 /dev/zero | tr '\\0' x; echo; echo next"), lines::add);
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0)).hasSize(ProcessRunner.MAX_LINE_LENGTH + " …[line truncated]".length())
                .endsWith("…[line truncated]");
        assertThat(lines.get(1)).isEqualTo("next");
    }

    @Test
    void displayQuotesArgumentsForLogs() {
        assertThat(Command.of(Duration.ofSeconds(1), "docker", "build", "-t", "a b", "it's", "").display())
                .isEqualTo("docker build -t 'a b' 'it'\\''s' ''");
    }

    /** lines holds the shell's pid and the background sleep's pid. */
    private void assertAllDead() throws InterruptedException {
        for (String pid : lines.subList(0, 2)) {
            long p = Long.parseLong(pid.strip());
            for (int i = 0; i < 50 && ProcessHandle.of(p).map(ProcessHandle::isAlive).orElse(false); i++) {
                Thread.sleep(100);
            }
            assertThat(ProcessHandle.of(p).map(ProcessHandle::isAlive).orElse(false))
                    .as("pid %s still alive", p).isFalse();
        }
    }
}
