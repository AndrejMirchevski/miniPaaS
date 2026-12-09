package dev.minipaas.backend.build.pipeline;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import dev.minipaas.backend.build.BuildStep;

/**
 * Runs the pipeline steps in order: clone → warm → build → push → deploy.
 * Stops at the first failure. The build's workspace is always deleted at the end.
 */
@Component
public class DeployPipeline {

    private final List<PipelineStep> steps;

    @Autowired
    public DeployPipeline(GitCloneStep clone, MavenWarmStep warm, ImageBuildStep build, ImagePushStep push,
            KubeDeployStep deploy) {
        this(List.of(clone, warm, build, push, deploy));
    }

    DeployPipeline(List<PipelineStep> steps) {
        this.steps = List.copyOf(steps);
    }

    /**
     * @param onStep called before each step starts (to record progress)
     * @throws StepFailedException  a step failed; nothing after it ran
     * @throws InterruptedException the build was cancelled
     */
    public void run(BuildContext ctx, Consumer<BuildStep> onStep) throws StepFailedException, InterruptedException {
        long started = System.nanoTime();
        try {
            Files.createDirectories(ctx.workspace());
            for (PipelineStep step : steps) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("build cancelled");
                }
                onStep.accept(step.step());
                ctx.info("==> " + step.step());
                long t = System.nanoTime();
                step.execute(ctx);
                ctx.info("<== " + step.step() + " done in " + seconds(t));
            }
            ctx.info("Pipeline finished in " + seconds(started) + ": " + ctx.image()
                    + (ctx.commitSha() == null ? "" : " (commit " + ctx.commitSha().substring(0, 7) + ")"));
        } catch (IOException e) {
            throw new StepFailedException(BuildStep.CLONE, "cannot create the build workspace: " + e.getMessage(), e);
        } finally {
            try {
                FileTrees.deleteRecursively(ctx.workspace());
            } catch (IOException e) {
                ctx.info("warning: could not delete workspace " + ctx.workspace() + ": " + e.getMessage());
            }
        }
    }

    private static String seconds(long startNanos) {
        Duration d = Duration.ofNanos(System.nanoTime() - startNanos);
        return String.format("%.1f s", d.toMillis() / 1000.0);
    }
}
