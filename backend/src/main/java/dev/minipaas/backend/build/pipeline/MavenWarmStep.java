package dev.minipaas.backend.build.pipeline;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import dev.minipaas.backend.build.BuildStep;
import dev.minipaas.backend.config.MinipaasProperties;
import dev.minipaas.backend.process.Command;
import dev.minipaas.backend.process.CommandFailedException;
import dev.minipaas.backend.process.ProcessRunner;

/**
 * Online only: downloads the app's Maven dependencies and plugins into the shared cache
 * (same image and command as scripts/warm-m2.sh), so the next build of this app also works
 * offline. Runs on a copy of the source, so the clone stays clean for docker build.
 */
@Component
public class MavenWarmStep implements PipelineStep {

    /**
     * Marks warm-up containers. Deliberately not minipaas.build: app images carry that label,
     * and containers inherit image labels, so the sweep below would hit users' containers.
     */
    static final String WARM_LABEL = "minipaas.warm";

    private final ProcessRunner runner;
    private final ConnectivityCheck connectivity;
    private final MinipaasProperties props;

    public MavenWarmStep(ProcessRunner runner, ConnectivityCheck connectivity, MinipaasProperties props) {
        this.runner = runner;
        this.connectivity = connectivity;
        this.props = props;
    }

    @Override
    public BuildStep step() {
        return BuildStep.WARM;
    }

    @Override
    public void execute(BuildContext ctx) throws StepFailedException, InterruptedException {
        if (!ctx.isMaven()) {
            ctx.info("No pom.xml: skipping the Maven cache warm-up");
            return;
        }
        boolean online = connectivity.isOnline(); // ≤ 2 s, DNS included
        if (Thread.interrupted()) {
            throw new InterruptedException("build cancelled");
        }
        if (!online) {
            ctx.info("Offline: skipping the Maven cache warm-up, using cached dependencies from " + props.m2Repo());
            return;
        }
        Path copy = ctx.workspace().resolve("warm");
        String container = "minipaas-warm-" + ctx.buildId();
        Command cmd;
        try {
            FileTrees.copy(ctx.sourceDir(), copy, Set.of(".git", "target"));
            Files.createDirectories(props.m2Repo());
            // run as the cache's owner, so every file in m2-repo keeps the same owner
            Object uid = Files.getAttribute(props.m2Repo(), "unix:uid");
            Object gid = Files.getAttribute(props.m2Repo(), "unix:gid");
            cmd = Command.of(props.buildTimeout(), "docker", "run", "--rm",
                    "--name", container, "--label", WARM_LABEL + "=" + ctx.buildId(),
                    "--user", uid + ":" + gid,
                    "-e", "HOME=/tmp", "-e", "MAVEN_CONFIG=/tmp/.m2",
                    "-v", props.m2Repo() + ":/m2",
                    "-v", copy + ":/src",
                    "-w", "/src",
                    props.mavenImage(),
                    "mvn", "-B", "-ntp", "-Dmaven.repo.local=/m2", "package", "-DskipTests");
        } catch (IOException e) {
            throw new StepFailedException(step(), "cannot prepare the Maven warm-up: " + e.getMessage(), e);
        }
        removeLeftoverContainers(ctx);
        ctx.info("Online: warming the Maven cache: " + cmd.display());
        boolean completed = false;
        try {
            runner.run(cmd, ctx::output);
            completed = true;
        } catch (CommandFailedException e) {
            throw new StepFailedException(step(), "Maven failed while downloading dependencies: " + e.getMessage(), e);
        } finally {
            if (!completed) {
                removeContainer(container); // --rm doesn't apply if docker run was killed early
            }
            try {
                FileTrees.deleteRecursively(copy);
            } catch (IOException e) {
                ctx.info("warning: could not delete " + copy + ": " + e.getMessage());
            }
        }
    }

    /**
     * Removes warm-up containers of earlier builds that were cancelled while Docker was still
     * creating them (they stay in state "created"). Never touches running containers.
     */
    private void removeLeftoverContainers(BuildContext ctx) throws InterruptedException {
        List<String> ids = new ArrayList<>();
        try {
            runner.run(Command.of(Duration.ofSeconds(30), "docker", "ps", "-aq", "--filter", "label=" + WARM_LABEL,
                    "--filter", "status=created", "--filter", "status=exited"), ids::add);
            if (!ids.isEmpty()) {
                List<String> rm = new ArrayList<>(List.of("docker", "rm", "-f"));
                rm.addAll(ids);
                runner.run(new Command(rm, null, Map.of(), Duration.ofSeconds(30)), line -> { });
                ctx.info("Removed " + ids.size() + " leftover warm-up container(s) of cancelled builds");
            }
        } catch (CommandFailedException e) {
            ctx.info("warning: could not clean up old warm-up containers: " + e.getMessage());
        }
    }

    /**
     * {@code docker rm -f} the warm-up container. Runs even when the build was cancelled: the
     * interrupt flag is cleared for this short command and restored afterwards.
     */
    private void removeContainer(String name) {
        boolean interrupted = Thread.interrupted();
        try {
            runner.run(Command.of(Duration.ofSeconds(30), "docker", "rm", "-f", name), line -> { });
        } catch (CommandFailedException e) {
            // already gone
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
