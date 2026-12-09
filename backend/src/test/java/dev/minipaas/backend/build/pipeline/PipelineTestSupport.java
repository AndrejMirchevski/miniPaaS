package dev.minipaas.backend.build.pipeline;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.revwalk.RevCommit;

import dev.minipaas.backend.config.MinipaasProperties;
import dev.minipaas.backend.process.Command;
import dev.minipaas.backend.process.CommandFailedException;
import dev.minipaas.backend.process.ProcessRunner;

final class PipelineTestSupport {

    private PipelineTestSupport() {
    }

    static MinipaasProperties props(Path home, Path dataDir, Path m2Repo) {
        return new MinipaasProperties(home, dataDir, m2Repo, "localhost:5000", "minipaas", "localhost",
                "maven:3-eclipse-temurin-21", Duration.ofMinutes(10), Duration.ofMinutes(3), Duration.ofSeconds(15));
    }

    static BuildContext context(long buildId, String app, String gitUrl, String subfolder, Path workspace,
            List<String> log) {
        return new BuildContext(buildId, app, gitUrl, subfolder, 8080, workspace, log::add);
    }

    /** Writes the files and commits them; returns the commit. Never signs (ignores a global gpgsign). */
    static RevCommit commit(Path repo, Map<String, String> files, String message) throws Exception {
        Git git = Files.isDirectory(repo.resolve(".git")) ? Git.open(repo.toFile())
                : Git.init().setDirectory(repo.toFile()).setInitialBranch("main").call();
        try (git) {
            for (var e : files.entrySet()) {
                Path f = repo.resolve(e.getKey());
                Files.createDirectories(f.getParent());
                Files.writeString(f, e.getValue());
            }
            git.add().addFilepattern(".").call();
            return git.commit().setMessage(message).setSign(false)
                    .setAuthor("test", "test@localhost").setCommitter("test", "test@localhost").call();
        }
    }

    static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    /** Records commands instead of running them; can fail on demand or inspect files during the "run". */
    static class FakeRunner extends ProcessRunner {
        final List<Command> commands = new CopyOnWriteArrayList<>();
        /** The docker subcommand ("run", "build", ...) that fails or is interrupted; null = all. */
        String failOn = null;
        int failWithExitCode = 0;
        boolean interrupt = false;
        /** Lines printed by "docker ps" (container IDs). */
        List<String> psOutput = List.of();
        Consumer<Command> duringRun = c -> { };

        @Override
        public Duration run(Command cmd, Consumer<String> onLine) throws CommandFailedException, InterruptedException {
            commands.add(cmd);
            String sub = cmd.args().get(1);
            if (sub.equals("ps")) {
                psOutput.forEach(onLine);
                return Duration.ZERO;
            }
            duringRun.accept(cmd);
            onLine.accept("fake output of " + sub);
            boolean target = failOn == null || failOn.equals(sub);
            if (target && interrupt) {
                throw new InterruptedException("cancelled");
            }
            if (target && failWithExitCode != 0) {
                throw CommandFailedException.exited(cmd, failWithExitCode);
            }
            return Duration.ZERO;
        }
    }

    static ConnectivityCheck connectivity(boolean online) {
        return new ConnectivityCheck() {
            @Override
            public boolean isOnline() {
                return online;
            }
        };
    }
}
