package dev.minipaas.backend.build.pipeline;

import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.connectivity;
import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.context;
import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.props;
import static dev.minipaas.backend.build.pipeline.PipelineTestSupport.write;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.minipaas.backend.build.BuildStep;
import dev.minipaas.backend.build.pipeline.PipelineTestSupport.FakeRunner;
import dev.minipaas.backend.config.MinipaasProperties;

class MavenWarmStepTest {

    @TempDir
    Path tmp;

    MinipaasProperties props;
    final FakeRunner runner = new FakeRunner();
    final List<String> log = new ArrayList<>();
    BuildContext ctx;

    @BeforeEach
    void setUp() throws Exception {
        props = props(tmp, tmp.resolve("data"), tmp.resolve("m2-repo"));
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        ctx = context(5, "demo", "file:///x", "app", ws, log);
        write(ws.resolve("src/app/pom.xml"), "<project/>");
        write(ws.resolve("src/app/src/Main.java"), "class Main {}");
        write(ws.resolve("src/app/target/old.jar"), "stale");
        write(ws.resolve("src/app/.git/HEAD"), "ref");
        ctx.setSourceDir(ws.resolve("src/app"));
        ctx.setMaven(true);
    }

    private MavenWarmStep step(boolean online) {
        return new MavenWarmStep(runner, connectivity(online), props);
    }

    @Test
    void skipsAppsWithoutPom() throws Exception {
        ctx.setMaven(false);
        step(true).execute(ctx);
        assertThat(runner.commands).isEmpty();
        assertThat(log).containsExactly("[minipaas] No pom.xml: skipping the Maven cache warm-up");
    }

    @Test
    void skipsWhenOffline() throws Exception {
        step(false).execute(ctx);
        assertThat(runner.commands).isEmpty();
        assertThat(log).singleElement().asString().startsWith("[minipaas] Offline: skipping");
    }

    @Test
    void onlineRunsMavenInContainerOnACleanCopyAsTheCacheOwner() throws Exception {
        AtomicReference<List<String>> filesSeen = new AtomicReference<>();
        runner.duringRun = cmd -> {
            String mount = cmd.args().stream().filter(a -> a.endsWith(":/src")).findFirst().orElseThrow();
            Path copy = Path.of(mount.substring(0, mount.length() - ":/src".length()));
            try (var files = Files.walk(copy)) {
                filesSeen.set(files.map(p -> copy.relativize(p).toString()).sorted().toList());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
        step(true).execute(ctx);

        Object uid = Files.getAttribute(props.m2Repo(), "unix:uid");
        Object gid = Files.getAttribute(props.m2Repo(), "unix:gid");
        Path copy = ctx.workspace().resolve("warm");
        assertThat(runner.commands).singleElement().satisfies(cmd -> assertThat(cmd.args()).containsExactly(
                "docker", "run", "--rm", "--user", uid + ":" + gid,
                "-e", "HOME=/tmp", "-e", "MAVEN_CONFIG=/tmp/.m2",
                "-v", props.m2Repo() + ":/m2", "-v", copy + ":/src", "-w", "/src",
                "maven:3-eclipse-temurin-21",
                "mvn", "-B", "-ntp", "-Dmaven.repo.local=/m2", "package", "-DskipTests"));
        assertThat(filesSeen.get()).containsExactly("", "pom.xml", "src", "src/Main.java"); // no .git, no target
        assertThat(Files.exists(copy)).isFalse(); // copy removed afterwards
        assertThat(Files.exists(ctx.sourceDir().resolve("target/old.jar"))).isTrue(); // source untouched
    }

    @Test
    void mavenFailureBecomesStepFailure() {
        runner.failWithExitCode = 1;
        assertThatThrownBy(() -> step(true).execute(ctx))
                .isInstanceOfSatisfying(StepFailedException.class, e -> {
                    assertThat(e.step()).isEqualTo(BuildStep.WARM);
                    assertThat(e.getMessage()).isEqualTo(
                            "Maven failed while downloading dependencies: 'docker' exited with code 1");
                });
        assertThat(Files.exists(ctx.workspace().resolve("warm"))).isFalse();
    }
}
