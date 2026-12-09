package dev.minipaas.backend.build.pipeline;

import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.context;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.minipaas.backend.build.BuildStep;

class DeployPipelineTest {

    @TempDir
    Path tmp;

    final List<String> log = new ArrayList<>();
    final List<String> executed = new ArrayList<>();

    private PipelineStep step(BuildStep id, boolean fail) {
        return new PipelineStep() {
            @Override
            public BuildStep step() {
                return id;
            }

            @Override
            public void execute(BuildContext ctx) throws StepFailedException {
                assertThat(Files.isDirectory(ctx.workspace())).isTrue();
                executed.add(id.name());
                if (fail) {
                    throw new StepFailedException(id, id + " broke");
                }
            }
        };
    }

    @Test
    void runsStepsInOrderReportsProgressAndDeletesWorkspace() throws Exception {
        Path ws = tmp.resolve("work/1");
        List<BuildStep> progress = new ArrayList<>();
        List<BuildStep> succeeded = new ArrayList<>();
        new DeployPipeline(List.of(step(BuildStep.CLONE, false), step(BuildStep.WARM, false),
                step(BuildStep.BUILD, false), step(BuildStep.PUSH, false), step(BuildStep.DEPLOY, false)))
                .run(context(1, "demo", "file:///x", ".", ws, log), new PipelineListener() {
                    @Override
                    public void stepStarted(BuildStep step) {
                        progress.add(step);
                    }

                    @Override
                    public void stepSucceeded(BuildStep step, BuildContext ctx) {
                        succeeded.add(step);
                    }
                });

        assertThat(executed).containsExactly("CLONE", "WARM", "BUILD", "PUSH", "DEPLOY");
        assertThat(progress).containsExactly(BuildStep.CLONE, BuildStep.WARM, BuildStep.BUILD, BuildStep.PUSH,
                BuildStep.DEPLOY);
        assertThat(succeeded).isEqualTo(progress);
        assertThat(log).contains("[minipaas] ==> CLONE", "[minipaas] ==> DEPLOY");
        assertThat(Files.exists(ws)).isFalse();
    }

    @Test
    void stopsAtFirstFailureAndStillDeletesWorkspace() {
        Path ws = tmp.resolve("work/2");
        assertThatThrownBy(() -> new DeployPipeline(List.of(step(BuildStep.CLONE, false),
                step(BuildStep.WARM, true), step(BuildStep.BUILD, false)))
                .run(context(2, "demo", "file:///x", ".", ws, log), s -> { }))
                .isInstanceOf(StepFailedException.class)
                .hasMessage("WARM broke");
        assertThat(executed).containsExactly("CLONE", "WARM");
        assertThat(Files.exists(ws)).isFalse();
    }

    @Test
    void cancelledBuildRunsNoFurtherSteps() {
        Path ws = tmp.resolve("work/3");
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> new DeployPipeline(List.of(step(BuildStep.CLONE, false)))
                    .run(context(3, "demo", "file:///x", ".", ws, log), s -> { }))
                    .isInstanceOf(InterruptedException.class);
        } finally {
            Thread.interrupted(); // clear, in case it wasn't consumed
        }
        assertThat(executed).isEmpty();
        assertThat(Files.exists(ws)).isFalse();
    }
}
