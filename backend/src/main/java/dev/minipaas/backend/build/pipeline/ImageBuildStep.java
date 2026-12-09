package dev.minipaas.backend.build.pipeline;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import dev.minipaas.backend.build.BuildStep;
import dev.minipaas.backend.config.MinipaasProperties;
import dev.minipaas.backend.process.Command;
import dev.minipaas.backend.process.CommandFailedException;
import dev.minipaas.backend.process.ProcessRunner;

/**
 * {@code docker build} with BuildKit; the Maven cache is available to the Dockerfile as the
 * named build context {@code m2} (see demo-app/Dockerfile).
 */
@Component
public class ImageBuildStep implements PipelineStep {

    private final ProcessRunner runner;
    private final MinipaasProperties props;

    public ImageBuildStep(ProcessRunner runner, MinipaasProperties props) {
        this.runner = runner;
        this.props = props;
    }

    @Override
    public BuildStep step() {
        return BuildStep.BUILD;
    }

    @Override
    public void execute(BuildContext ctx) throws StepFailedException, InterruptedException {
        String image = props.imageFor(ctx.appName(), ctx.buildId());
        List<String> args = new ArrayList<>(List.of("docker", "build",
                "--progress=plain",
                "--build-context", "m2=" + props.m2Repo(),
                "-f", ctx.dockerfile().toString(),
                "-t", image,
                "--label", "minipaas.app=" + ctx.appName(),
                "--label", "minipaas.build=" + ctx.buildId()));
        if (ctx.usesTemplate()) {
            args.addAll(List.of("--build-arg", "MAVEN_IMAGE=" + props.mavenImage()));
        }
        args.add(ctx.sourceDir().toString());
        Command cmd = new Command(args, null, Map.of(), props.buildTimeout());
        ctx.info("Building image " + image);
        ctx.info(cmd.display());
        try {
            runner.run(cmd, ctx::output);
        } catch (CommandFailedException e) {
            throw new StepFailedException(step(), "docker build failed: " + e.getMessage(), e);
        }
        ctx.setImage(image);
    }
}
