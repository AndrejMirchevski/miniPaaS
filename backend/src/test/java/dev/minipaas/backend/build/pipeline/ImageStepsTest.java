package dev.minipaas.backend.build.pipeline;

import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.context;
import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.props;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.minipaas.backend.build.BuildStep;
import dev.minipaas.backend.build.pipeline.PipelineTestSupport.FakeRunner;
import dev.minipaas.backend.config.MinipaasProperties;

class ImageStepsTest {

    @TempDir
    Path tmp;

    MinipaasProperties props;
    final FakeRunner runner = new FakeRunner();
    final List<String> log = new ArrayList<>();
    BuildContext ctx;

    @BeforeEach
    void setUp() {
        props = props(tmp, tmp.resolve("data"), Path.of("/cache/m2-repo"));
        ctx = context(42, "demo", "file:///x", "app", tmp.resolve("ws"), log);
        ctx.setSourceDir(tmp.resolve("ws/src/app"));
    }

    @Test
    void buildsWithMavenCacheContextAndLabels() throws Exception {
        ctx.setDockerfile(tmp.resolve("ws/src/app/Dockerfile"), false);
        new ImageBuildStep(runner, props).execute(ctx);
        assertThat(runner.commands.getFirst().args()).containsExactly(
                "docker", "build", "--progress=plain",
                "--build-context", "m2=/cache/m2-repo",
                "-f", tmp.resolve("ws/src/app/Dockerfile").toString(),
                "-t", "localhost:5000/demo:b42",
                "--label", "minipaas.app=demo", "--label", "minipaas.build=42",
                tmp.resolve("ws/src/app").toString());
        assertThat(ctx.image()).isEqualTo("localhost:5000/demo:b42");
    }

    @Test
    void templateBuildPassesTheMavenImage() throws Exception {
        ctx.setDockerfile(tmp.resolve("ws/Dockerfile.minipaas"), true);
        new ImageBuildStep(runner, props).execute(ctx);
        assertThat(runner.commands.getFirst().args())
                .containsSequence("--build-arg", "MAVEN_IMAGE=maven:3-eclipse-temurin-21")
                .endsWith(tmp.resolve("ws/src/app").toString());
    }

    @Test
    void failedBuildLeavesNoImage() {
        ctx.setDockerfile(tmp.resolve("ws/src/app/Dockerfile"), false);
        runner.failWithExitCode = 1;
        assertThatThrownBy(() -> new ImageBuildStep(runner, props).execute(ctx))
                .isInstanceOfSatisfying(StepFailedException.class,
                        e -> assertThat(e.step()).isEqualTo(BuildStep.BUILD))
                .hasMessage("docker build failed: 'docker' exited with code 1");
        assertThat(ctx.image()).isNull();
    }

    @Test
    void pushesTheBuiltImage() throws Exception {
        ctx.setImage("localhost:5000/demo:b42");
        new ImagePushStep(runner, props).execute(ctx);
        assertThat(runner.commands.getFirst().args()).containsExactly("docker", "push", "localhost:5000/demo:b42");
    }

    @Test
    void pushFailureHintsAtTheRegistry() {
        ctx.setImage("localhost:5000/demo:b42");
        runner.failWithExitCode = 1;
        assertThatThrownBy(() -> new ImagePushStep(runner, props).execute(ctx))
                .isInstanceOfSatisfying(StepFailedException.class,
                        e -> assertThat(e.step()).isEqualTo(BuildStep.PUSH))
                .hasMessageContaining("is the registry running?");
    }
}
