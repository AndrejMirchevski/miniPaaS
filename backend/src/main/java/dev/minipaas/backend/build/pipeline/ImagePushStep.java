package dev.minipaas.backend.build.pipeline;

import org.springframework.stereotype.Component;

import dev.minipaas.backend.build.BuildStep;
import dev.minipaas.backend.config.MinipaasProperties;
import dev.minipaas.backend.process.Command;
import dev.minipaas.backend.process.CommandFailedException;
import dev.minipaas.backend.process.ProcessRunner;

/** {@code docker push} to the local registry, where k3s pulls from. */
@Component
public class ImagePushStep implements PipelineStep {

    private final ProcessRunner runner;
    private final MinipaasProperties props;

    public ImagePushStep(ProcessRunner runner, MinipaasProperties props) {
        this.runner = runner;
        this.props = props;
    }

    @Override
    public BuildStep step() {
        return BuildStep.PUSH;
    }

    @Override
    public void execute(BuildContext ctx) throws StepFailedException, InterruptedException {
        Command cmd = Command.of(props.buildTimeout(), "docker", "push", ctx.image());
        ctx.info("Pushing " + ctx.image());
        try {
            runner.run(cmd, ctx::output);
        } catch (CommandFailedException e) {
            throw new StepFailedException(step(), "docker push failed: " + e.getMessage()
                    + " (is the registry running? docker ps --filter name=registry)", e);
        }
    }
}
