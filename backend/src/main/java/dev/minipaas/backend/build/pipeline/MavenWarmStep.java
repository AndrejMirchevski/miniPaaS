package dev.minipaas.backend.build.pipeline;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
        if (!connectivity.isOnline()) {
            ctx.info("Offline: skipping the Maven cache warm-up, using cached dependencies from " + props.m2Repo());
            return;
        }
        Path copy = ctx.workspace().resolve("warm");
        Command cmd;
        try {
            FileTrees.copy(ctx.sourceDir(), copy, Set.of(".git", "target"));
            Files.createDirectories(props.m2Repo());
            // run as the cache's owner, so every file in m2-repo keeps the same owner
            Object uid = Files.getAttribute(props.m2Repo(), "unix:uid");
            Object gid = Files.getAttribute(props.m2Repo(), "unix:gid");
            cmd = Command.of(props.buildTimeout(), "docker", "run", "--rm",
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
        ctx.info("Online: warming the Maven cache: " + cmd.display());
        try {
            runner.run(cmd, ctx::output);
        } catch (CommandFailedException e) {
            throw new StepFailedException(step(), "Maven failed while downloading dependencies: " + e.getMessage(), e);
        } finally {
            try {
                FileTrees.deleteRecursively(copy);
            } catch (IOException e) {
                ctx.info("warning: could not delete " + copy + ": " + e.getMessage());
            }
        }
    }
}
