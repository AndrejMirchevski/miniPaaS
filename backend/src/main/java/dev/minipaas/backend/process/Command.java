package dev.minipaas.backend.process;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * A command to run: an argument list (never a shell string), working directory, extra
 * environment variables and a timeout.
 */
public record Command(List<String> args, Path workDir, Map<String, String> env, Duration timeout) {

    public Command {
        args = List.copyOf(args);
        if (args.isEmpty()) {
            throw new IllegalArgumentException("command must not be empty");
        }
        env = Map.copyOf(env);
        Objects.requireNonNull(timeout, "timeout");
    }

    public static Command of(Duration timeout, String... args) {
        return new Command(List.of(args), null, Map.of(), timeout);
    }

    public Command inDir(Path dir) {
        return new Command(args, dir, env, timeout);
    }

    public Command withEnv(Map<String, String> extraEnv) {
        return new Command(args, workDir, extraEnv, timeout);
    }

    /** Human-readable form for logs, e.g. {@code docker build -t 'a b' .}. */
    public String display() {
        return args.stream()
                .map(a -> a.isEmpty() || a.matches(".*[\\s'\"$`\\\\].*") ? "'" + a.replace("'", "'\\''") + "'" : a)
                .collect(Collectors.joining(" "));
    }
}
