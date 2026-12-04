package dev.minipaas.backend.process;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Runs external commands (docker, Maven in a container, ...) as argument lists, never via a shell.
 * <ul>
 * <li>stdout and stderr are merged and passed line by line to a callback while the process runs;</li>
 * <li>on timeout the process tree is killed and {@link CommandFailedException} is thrown;</li>
 * <li>if the calling thread is interrupted (= build cancelled) the process tree is killed and
 * {@link InterruptedException} is thrown.</li>
 * </ul>
 */
@Component
public class ProcessRunner {

    private static final Logger log = LoggerFactory.getLogger(ProcessRunner.class);

    /** Longer lines are cut, so one huge line can't exhaust memory. */
    static final int MAX_LINE_LENGTH = 8192;
    private static final Duration GRACE_PERIOD = Duration.ofSeconds(5);

    /**
     * Runs the command and blocks until it ends.
     *
     * @param onLine receives every output line (without line terminator), in order
     * @return how long the command ran
     */
    public Duration run(Command cmd, Consumer<String> onLine) throws CommandFailedException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd.args()).redirectErrorStream(true);
        if (cmd.workDir() != null) {
            pb.directory(cmd.workDir().toFile());
        }
        pb.environment().putAll(cmd.env());

        long start = System.nanoTime();
        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw CommandFailedException.couldNotStart(cmd, e);
        }
        try {
            process.getOutputStream().close(); // no stdin: a command that asks for input gets EOF instead of hanging
        } catch (IOException ignored) {
            // nothing to close
        }
        Thread reader = Thread.ofVirtual().name("proc-out-" + process.pid()).start(() -> pump(process, onLine));
        try {
            if (!process.waitFor(cmd.timeout().toMillis(), TimeUnit.MILLISECONDS)) {
                killTree(process);
                reader.join(GRACE_PERIOD);
                throw CommandFailedException.timedOut(cmd);
            }
            reader.join(); // process ended: drain the remaining output
        } catch (InterruptedException e) {
            killTree(process);
            reader.join(GRACE_PERIOD.toMillis());
            throw e;
        }
        int exit = process.exitValue();
        if (exit != 0) {
            throw CommandFailedException.exited(cmd, exit);
        }
        return Duration.ofNanos(System.nanoTime() - start);
    }

    private static void pump(Process process, Consumer<String> onLine) {
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                onLine.accept(line.length() > MAX_LINE_LENGTH
                        ? line.substring(0, MAX_LINE_LENGTH) + " …[line truncated]"
                        : line);
            }
        } catch (IOException e) {
            // stream closed because the process was killed: expected on timeout/cancel
            log.debug("output of pid {} closed: {}", process.pid(), e.getMessage());
        }
    }

    /** SIGTERM to the process and all its descendants, SIGKILL after a grace period. */
    static void killTree(Process process) {
        process.descendants().forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            if (!process.waitFor(GRACE_PERIOD.toMillis(), TimeUnit.MILLISECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }
}
